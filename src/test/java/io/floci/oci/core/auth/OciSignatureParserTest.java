package io.floci.oci.core.auth;

import io.floci.oci.testing.SecurityTokens;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class OciSignatureParserTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..aaaatenancy";
    private static final String USER = "ocid1.user.oc1..aaaauser";
    private static final String FINGERPRINT = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99";

    private static String header(String keyId) {
        return "Signature version=\"1\",keyId=\"" + keyId + "\","
                + "algorithm=\"rsa-sha256\",headers=\"date (request-target) host\","
                + "signature=\"ZmFrZXNpZ25hdHVyZQ==\"";
    }

    @Test
    void parsesTenancyUserFingerprintTriple() {
        Optional<AuthContext> auth =
                OciSignatureParser.parse(header(TENANCY + "/" + USER + "/" + FINGERPRINT));
        assertTrue(auth.isPresent());
        assertEquals(TENANCY, auth.get().tenancyId());
        assertEquals(USER, auth.get().userId());
        assertEquals(FINGERPRINT, auth.get().fingerprint());
    }

    @Test
    void schemeIsCaseInsensitive() {
        String h = header(TENANCY + "/" + USER + "/" + FINGERPRINT)
                .replaceFirst("Signature", "signature");
        assertTrue(OciSignatureParser.parse(h).isPresent());
    }

    @Test
    void rejectsMissingHeader() {
        assertTrue(OciSignatureParser.parse(null).isEmpty());
        assertTrue(OciSignatureParser.parse("").isEmpty());
    }

    @Test
    void rejectsOtherSchemes() {
        assertTrue(OciSignatureParser.parse("Bearer some-token").isEmpty());
        assertFalse(OciSignatureParser.isSignatureScheme("Bearer some-token"));
    }

    @Test
    void parsesTheTenantAndSubjectOfASecurityTokenKeyId() {
        Optional<AuthContext> auth =
                OciSignatureParser.parse(header("ST$" + SecurityTokens.session(TENANCY, USER)));
        assertTrue(auth.isPresent());
        assertEquals(TENANCY, auth.get().tenancyId());
        assertEquals(USER, auth.get().userId());
        assertNull(auth.get().fingerprint());
    }

    @Test
    void rejectsSecurityTokensItCannotReadACallerFrom() {
        assertTrue(OciSignatureParser.parse(header("ST$eyJhbGciOi")).isEmpty());
        assertTrue(OciSignatureParser.parse(header("ST$a.!!!.c")).isEmpty());
        assertTrue(OciSignatureParser.parse(header("ST$a.e30.c.d")).isEmpty());
        assertTrue(OciSignatureParser.parse(
                header("ST$" + SecurityTokens.jwt("{\"sub\":\"" + USER + "\"}"))).isEmpty());
        assertTrue(OciSignatureParser.parse(
                header("ST$" + SecurityTokens.jwt("{\"tenant\":\"" + TENANCY + "\",\"sub\":\"\"}"))).isEmpty());
        assertTrue(OciSignatureParser.parse(
                header("ST$" + SecurityTokens.jwt("{\"tenant\":42,\"sub\":\"" + USER + "\"}"))).isEmpty());
        assertTrue(OciSignatureParser.parse(header("ST$" + SecurityTokens.jwt(
                "{\"res_tenant\":\"" + TENANCY + "\"}"))).isEmpty());
        assertTrue(OciSignatureParser.parse(header("ST$" + SecurityTokens.jwt(
                "{\"tenant\":\"a/b\",\"sub\":\"" + USER + "\"}"))).isEmpty());
    }

    @Test
    void parsesAResourcePrincipalTokenAsItsResourceTenancyAndResource() {
        String token = SecurityTokens.jwt("{\"res_tenant\":\"" + TENANCY + "\",\"sub\":\"ocid1.fnfunc.oc1..fn\","
                + "\"ptype\":\"resource\"}");

        AuthContext caller = OciSignatureParser.parse(header("ST$" + token)).orElseThrow();

        assertEquals(TENANCY, caller.tenancyId());
        assertEquals("ocid1.fnfunc.oc1..fn", caller.userId());
        assertEquals(PrincipalKind.SECURITY_TOKEN, caller.kind());
        assertTrue(OciSignatureParser.isPrincipalToken(token));
        assertFalse(OciSignatureParser.isPrincipalToken(SecurityTokens.session(TENANCY, USER)));
    }

    @Test
    void rejectsMalformedKeyId() {
        assertTrue(OciSignatureParser.parse(header("just-one-part")).isEmpty());
        assertTrue(OciSignatureParser.parse(header("a/b")).isEmpty());
        assertTrue(OciSignatureParser.parse(header("a//c")).isEmpty());
        assertTrue(OciSignatureParser.parse(
                "Signature version=\"1\",algorithm=\"rsa-sha256\"").isEmpty());
    }
}
