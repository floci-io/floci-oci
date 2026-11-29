package io.floci.oci.services.streaming;

import io.floci.oci.core.auth.AuthTokenResolver;
import io.floci.oci.core.tenancy.TenancyRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;
import java.util.function.Function;

/**
 * Checks the SASL/PLAIN credentials a Kafka client presents to a stream pool's endpoint: the username
 * {@code <tenancyName>/[<domain>/]<username>/<streamPoolId>} names this pool and the name of the
 * pool's tenancy, and the password is an active Identity auth token of that user in that tenancy
 * (Streaming/Tasks/kafkacompatibility_topic-Configuration.htm).
 */
@ApplicationScoped
public class StreamPoolSaslAuthenticator {

    private final AuthTokenResolver authTokens;
    private final Function<String, String> tenancyName;

    @Inject
    public StreamPoolSaslAuthenticator(AuthTokenResolver authTokens, TenancyRegistry tenancies) {
        this(authTokens, tenancyId -> tenancies.get(tenancyId).getName());
    }

    StreamPoolSaslAuthenticator(AuthTokenResolver authTokens, Function<String, String> tenancyName) {
        this.authTokens = authTokens;
        this.tenancyName = tenancyName;
    }

    /** Whether {@code username} and {@code password} may connect to pool {@code streamPoolId} of {@code tenancyId}. */
    public boolean accepts(String streamPoolId, String tenancyId, String username, String password) {
        Optional<KafkaSaslUsername> parsed = KafkaSaslUsername.parse(username);
        if (parsed.isEmpty() || !parsed.get().streamPoolId().equals(streamPoolId)) {
            return false;
        }
        KafkaSaslUsername name = parsed.get();
        return authTokens.resolve(tenancy -> tenancy.equals(tenancyId)
                        && name.tenancyName().equals(tenancyName.apply(tenancy)), name.userName(), password)
                .isPresent();
    }
}
