package io.floci.oci.services.streaming;

import io.floci.oci.core.auth.AuthContext;
import io.floci.oci.core.auth.AuthTokenResolver;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamPoolSaslAuthenticatorTest {

    private static final String TENANCY = "ocid1.tenancy.oc1..acme";
    private static final String OTHER_TENANCY = "ocid1.tenancy.oc1..other";
    private static final String POOL = "ocid1.streampool.oc1.us-ashburn-1.amaaaaaapool";
    private static final String TOKEN = "s3cr3t-token";

    /** alice has TOKEN in both tenancies, named acme and other. */
    private static final AuthTokenResolver TOKENS = (inTenancy, userName, token) -> {
        for (String tenancy : new String[] {TENANCY, OTHER_TENANCY}) {
            if (inTenancy.test(tenancy) && "alice".equals(userName) && TOKEN.equals(token)) {
                return Optional.of(AuthContext.unknown(tenancy, "ocid1.user.oc1..alice"));
            }
        }
        return Optional.empty();
    };

    private final StreamPoolSaslAuthenticator authenticator = new StreamPoolSaslAuthenticator(TOKENS,
            Map.of(TENANCY, "acme", OTHER_TENANCY, "other")::get);

    @Test
    void accepts_theUsersTokenForThisPool() {
        assertTrue(authenticator.accepts(POOL, TENANCY, "acme/alice/" + POOL, TOKEN));
        assertTrue(authenticator.accepts(POOL, TENANCY, "acme/Default/alice/" + POOL, TOKEN));
    }

    @Test
    void accepts_wrongToken_isRefused() {
        assertFalse(authenticator.accepts(POOL, TENANCY, "acme/alice/" + POOL, TOKEN + "x"));
    }

    @Test
    void accepts_anotherPoolsOcid_isRefused() {
        assertFalse(authenticator.accepts(POOL, TENANCY, "acme/alice/ocid1.streampool.oc1.us-ashburn-1.other",
                TOKEN));
    }

    @Test
    void accepts_anotherTenancysName_isRefused() {
        assertFalse(authenticator.accepts(POOL, TENANCY, "other/alice/" + POOL, TOKEN));
        assertFalse(authenticator.accepts(POOL, TENANCY, "nope/alice/" + POOL, TOKEN));
    }

    @Test
    void accepts_malformedUsername_isRefused() {
        assertFalse(authenticator.accepts(POOL, TENANCY, "alice", TOKEN));
        assertFalse(authenticator.accepts(POOL, TENANCY, "acme/alice/" + POOL + "/extra/x", TOKEN));
    }
}
