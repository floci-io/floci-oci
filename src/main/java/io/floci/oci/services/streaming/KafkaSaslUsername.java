package io.floci.oci.services.streaming;

import java.util.Optional;

/**
 * The SASL/PLAIN username of a stream pool's Kafka endpoint. OCI documents it as
 * {@code tenancyName/domain/username/streamPoolId} and shows {@code tenancyName/username/streamPoolId}
 * in its Java and librdkafka examples (Streaming/Tasks/kafkacompatibility_topic-Configuration.htm), so
 * both forms are accepted. floci-oci has no identity domains, so the domain segment is accepted and
 * not checked, as OCIR does with its login username.
 */
record KafkaSaslUsername(String tenancyName, String userName, String streamPoolId) {

    static Optional<KafkaSaslUsername> parse(String username) {
        if (username == null) {
            return Optional.empty();
        }
        String[] segments = username.split("/", -1);
        if (segments.length < 3 || segments.length > 4) {
            return Optional.empty();
        }
        for (String segment : segments) {
            if (segment.isEmpty()) {
                return Optional.empty();
            }
        }
        return Optional.of(new KafkaSaslUsername(segments[0], segments[segments.length - 2],
                segments[segments.length - 1]));
    }
}
