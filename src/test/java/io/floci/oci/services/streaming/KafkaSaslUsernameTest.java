package io.floci.oci.services.streaming;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KafkaSaslUsernameTest {

    private static final String POOL = "ocid1.streampool.oc1.us-ashburn-1.amaaaaaapool";

    @Test
    void parse_threeSegments_readsTenancyUserAndPool() {
        assertEquals(Optional.of(new KafkaSaslUsername("acme", "alice", POOL)),
                KafkaSaslUsername.parse("acme/alice/" + POOL));
    }

    @Test
    void parse_fourSegments_skipsTheDomain() {
        assertEquals(Optional.of(new KafkaSaslUsername("acme", "alice@example.com", POOL)),
                KafkaSaslUsername.parse("acme/Default/alice@example.com/" + POOL));
    }

    @Test
    void parse_otherShapes_areRejected() {
        assertTrue(KafkaSaslUsername.parse(null).isEmpty());
        assertTrue(KafkaSaslUsername.parse("acme/alice").isEmpty());
        assertTrue(KafkaSaslUsername.parse("acme/a/b/c/" + POOL).isEmpty());
        assertTrue(KafkaSaslUsername.parse("acme//" + POOL).isEmpty());
        assertTrue(KafkaSaslUsername.parse("/alice/" + POOL).isEmpty());
        assertTrue(KafkaSaslUsername.parse("acme/alice/").isEmpty());
    }
}
