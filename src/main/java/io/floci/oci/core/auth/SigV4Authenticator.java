package io.floci.oci.core.auth;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.AccessKeyResolver.ResolvedAccessKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Applies {@code floci-oci.auth.signature-verification} to an Amazon S3 Compatibility API request
 * signed with SigV4, in the {@code Authorization} header or as a presigned URL.
 *
 * <ul>
 *   <li>{@code off}: the access key only names the tenancy and user; nothing is verified.</li>
 *   <li>{@code known-keys}: a key with a stored secret must verify. An unknown key, and a key created
 *       before secrets were stored, pass unverified.</li>
 *   <li>{@code strict}: the key must exist, have a secret and verify.</li>
 * </ul>
 *
 * <p>Error codes, statuses and their order follow S3, as ported from floci-aws
 * ({@code S3HeaderSignatureFilter}, {@code PreSignedUrlFilter}): a malformed header is
 * {@code 400 AuthorizationHeaderMalformed}, a malformed presigned query
 * {@code 400 AuthorizationQueryParametersError}, an unknown key {@code 403 InvalidAccessKeyId}, a
 * header-signed request more than fifteen minutes from the clock {@code 403 RequestTimeTooSkewed}, an
 * expired presigned URL {@code 403 AccessDenied}, and a signature that does not verify
 * {@code 403 SignatureDoesNotMatch}. Every {@code x-amz-*} header the request carries must be among the
 * signed headers, or a signature that verifies is still {@code 403 AccessDenied}, and a presigned query that
 * repeats one of its authentication parameters is {@code 400 AuthorizationQueryParametersError}. An
 * {@code Authorization} header together with a presigned {@code X-Amz-Algorithm} query is
 * {@code 400 InvalidArgument} in every mode but {@code off}, and a verified presigned request that declares a
 * signed streaming payload is {@code 400 InvalidRequest}, since its chunk signatures have no seed to chain
 * from. Credentials
 * that name no access key at all (an {@code Authorization} header in another scheme, a lone
 * {@code X-Amz-Algorithm}) count as none in the modes that do not verify them. The scope's region is not checked against the Host: OCI lets
 * clients sign with {@code us-east-1}. For a verified {@code STREAMING-AWS4-HMAC-SHA256-PAYLOAD[-TRAILER]}
 * upload the outcome carries the {@link ChunkSigning} the body's chunk and trailer signatures are checked
 * with as it is read. No message ever repeats a signature.
 */
@ApplicationScoped
public class SigV4Authenticator {

    private static final Logger LOG = Logger.getLogger(SigV4Authenticator.class);

    public static final Duration MAX_CLOCK_SKEW = Duration.ofMinutes(15);
    public static final long MAX_PRESIGNED_EXPIRY_SECONDS = 604800;
    public static final String SIGNATURE_DOES_NOT_MATCH = "The request signature we calculated does not match the "
            + "signature you provided. Check your key and signing method.";
    static final String UNKNOWN_ACCESS_KEY = "The AWS Access Key Id you provided does not exist in our records.";
    static final String LEGACY_ACCESS_KEY = "The Customer Secret Key was created before floci-oci stored secrets, "
            + "so its signature cannot be verified. Create a new Customer Secret Key.";
    static final String PRESIGNED_SIGNED_STREAMING = "A presigned request cannot carry a signed streaming "
            + "payload; sign the request in the Authorization header to stream it.";
    private static final String MALFORMED_HEADER = "AuthorizationHeaderMalformed";
    private static final String MALFORMED_QUERY = "AuthorizationQueryParametersError";
    private static final String MISSING_QUERY_PARAMETERS = "Query-string authentication version 4 requires the "
            + "X-Amz-Algorithm, X-Amz-Credential, X-Amz-Signature, X-Amz-Date, X-Amz-SignedHeaders, and "
            + "X-Amz-Expires parameters.";
    static final String HEADERS_NOT_SIGNED = "There were headers present in the request which were not signed";
    static final String ONE_AUTH_MECHANISM = "Only one auth mechanism allowed; only the X-Amz-Algorithm query "
            + "parameter, Signature query string parameter or the Authorization header should be specified";
    private static final List<String> QUERY_AUTH_PARAMETERS = List.of("X-Amz-Algorithm", "X-Amz-Credential",
            "X-Amz-Date", "X-Amz-Expires", "X-Amz-SignedHeaders", SigV4Canonicalizer.SIGNATURE_PARAMETER,
            "X-Amz-Security-Token", "X-Amz-Content-Sha256");
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private final SignatureVerificationMode mode;
    private final Function<String, Optional<ResolvedAccessKey>> keys;
    private final Clock clock;

    @Inject
    public SigV4Authenticator(EmulatorConfig config, Instance<AccessKeyResolver> resolvers) {
        this(config.auth().signatureVerification(),
                accessKey -> resolvers.stream()
                        .map(resolver -> resolver.resolve(accessKey))
                        .flatMap(Optional::stream)
                        .findFirst(),
                Clock.systemUTC());
    }

    /** An authenticator outside CDI, for tests: {@code keys} stands in for Identity. */
    public SigV4Authenticator(SignatureVerificationMode mode, Function<String, Optional<ResolvedAccessKey>> keys,
                              Clock clock) {
        this.mode = mode;
        this.keys = keys;
        this.clock = clock;
    }

    public SignatureVerificationMode mode() {
        return mode;
    }

    /**
     * One request as the client sent it, before any URI rewrite.
     *
     * @param rawPath        the path exactly as sent
     * @param rawQuery       the raw query, or null
     * @param header         a header's first value by name, or null when it is absent
     * @param queryParameter a decoded query parameter's first value by name, or null when it is absent
     * @param headerNames    the names of every header the request carries, in any case
     */
    public record S3Request(String method, String rawPath, String rawQuery, UnaryOperator<String> header,
                            UnaryOperator<String> queryParameter, Set<String> headerNames) {

        /** A request whose header names are not listed, so no header counts as unsigned. */
        public S3Request(String method, String rawPath, String rawQuery, UnaryOperator<String> header,
                         UnaryOperator<String> queryParameter) {
            this(method, rawPath, rawQuery, header, queryParameter, Set.of());
        }
    }

    /**
     * An S3 error the request is refused with; {@code extra} holds the elements S3 adds after the message
     * for this code, in order.
     */
    public record Rejection(int status, String code, String message, Map<String, String> extra) {

        public Rejection(int status, String code, String message) {
            this(status, code, message, Map.of());
        }
    }

    /**
     * The outcome for one request: no SigV4 credentials at all ({@link #anonymous()}), credentials that
     * pass with the caller they name (null for a key no Customer Secret Key owns), or a rejection. A
     * verified signed streaming upload also carries the {@link ChunkSigning} its chunks are checked with.
     */
    public record Outcome(boolean credentialed, AuthContext caller, Rejection rejection, ChunkSigning chunkSigning) {

        static Outcome none() {
            return new Outcome(false, null, null, null);
        }

        static Outcome accepted(AuthContext caller) {
            return new Outcome(true, caller, null, null);
        }

        static Outcome accepted(AuthContext caller, ChunkSigning chunkSigning) {
            return new Outcome(true, caller, null, chunkSigning);
        }

        static Outcome rejected(int status, String code, String message) {
            return new Outcome(true, null, new Rejection(status, code, message), null);
        }

        static Outcome rejected(Rejection rejection) {
            return new Outcome(true, null, rejection, null);
        }

        public Optional<ChunkSigning> chunkSigningIfAny() {
            return Optional.ofNullable(chunkSigning);
        }

        public boolean anonymous() {
            return !credentialed;
        }

        public boolean isRejected() {
            return rejection != null;
        }

        public Optional<AuthContext> callerIfAny() {
            return Optional.ofNullable(caller);
        }
    }

    /** The signature a request carries, once its structure has been checked. */
    private record Signed(String accessKey, String scopeDate, String region, String signedHeaders,
                          String signature, Instant signedAt, Long expiresSeconds, String payloadHash,
                          boolean presigned) {
    }

    /** Either the parsed signature or why its structure is refused. */
    private record Parsed(Signed signed, Outcome rejection) {
    }

    /**
     * The refusal of a request that carries an {@code Authorization} header, in any scheme and even blank,
     * together with a presigned {@code X-Amz-Algorithm} query, or empty when it does not or the mode is
     * {@code off}. {@code SignatureAuthFilter} applies it before choosing between OCI and SigV4
     * authentication, so an OCI-signed header does not escape it.
     */
    public Optional<Outcome> mixedAuthRejection(S3Request request) {
        if (mode == SignatureVerificationMode.OFF || request.header().apply("Authorization") == null
                || request.queryParameter().apply("X-Amz-Algorithm") == null) {
            return Optional.empty();
        }
        // S3 names the header in ArgumentName and echoes it in ArgumentValue; the value carries the
        // signature, so it is left out here.
        return Optional.of(Outcome.rejected(new Rejection(400, "InvalidArgument", ONE_AUTH_MECHANISM,
                Map.of("ArgumentName", "Authorization"))));
    }

    public Outcome authenticate(S3Request request) {
        Optional<Outcome> mixed = mixedAuthRejection(request);
        if (mixed.isPresent()) {
            return mixed.get();
        }
        String authorization = request.header().apply("Authorization");
        boolean hasHeader = authorization != null && !authorization.isBlank();
        boolean presigned = !hasHeader && (request.queryParameter().apply("X-Amz-Algorithm") != null
                || request.queryParameter().apply("X-Amz-Credential") != null
                || request.queryParameter().apply(SigV4Canonicalizer.SIGNATURE_PARAMETER) != null);
        if (!hasHeader && !presigned) {
            return Outcome.none();
        }
        Optional<String> accessKey = presigned
                ? AccessKeyResolver.presignedAccessKey(request.queryParameter().apply("X-Amz-Credential"))
                : AccessKeyResolver.sigV4AccessKey(authorization);
        if (accessKey.isEmpty() && mode != SignatureVerificationMode.STRICT) {
            // Nothing names a key, so nothing could verify: the request is unsigned, and
            // require-signature refuses it like any other.
            return Outcome.none();
        }
        Optional<ResolvedAccessKey> key = accessKey.flatMap(keys);
        AuthContext named = key.map(ResolvedAccessKey::caller).orElse(null);
        if (mode == SignatureVerificationMode.OFF) {
            return Outcome.accepted(named);
        }
        if (mode == SignatureVerificationMode.KNOWN_KEYS && (key.isEmpty() || !key.get().hasSecret())) {
            return Outcome.accepted(named);
        }

        Parsed parsed = presigned ? parseQuery(request) : parseHeader(request, authorization);
        if (parsed.rejection() != null) {
            return parsed.rejection();
        }
        Signed signed = parsed.signed();
        if (key.isEmpty()) {
            return Outcome.rejected(403, "InvalidAccessKeyId", UNKNOWN_ACCESS_KEY);
        }
        if (!key.get().hasSecret()) {
            return Outcome.rejected(403, "InvalidAccessKeyId", LEGACY_ACCESS_KEY);
        }
        Outcome stale = freshness(signed);
        if (stale != null) {
            return stale;
        }
        if (!SigV4Canonicalizer.signs(signed.signedHeaders(), "host")
                || !signatureMatches(request, signed, key.get().secret())) {
            LOG.debugv("SigV4 signature mismatch for access key {0} on {1} {2}", signed.accessKey(),
                    request.method(), request.rawPath());
            return Outcome.rejected(403, "SignatureDoesNotMatch", SIGNATURE_DOES_NOT_MATCH);
        }
        List<String> unsigned = unsignedAmzHeaders(request.headerNames(), signed.signedHeaders());
        if (!unsigned.isEmpty()) {
            LOG.debugv("Unsigned x-amz headers {0} on {1} {2}", unsigned, request.method(), request.rawPath());
            return Outcome.rejected(new Rejection(403, "AccessDenied", HEADERS_NOT_SIGNED,
                    Map.of("HeadersNotSigned", String.join(", ", unsigned))));
        }
        if (signed.presigned() && ChunkSigning.isSignedStreaming(signed.payloadHash())) {
            // A presigned URL has no seed signature in a header for chunk signatures to chain from, so a
            // signed streaming body could not be checked; it is refused rather than stored unchecked.
            return Outcome.rejected(400, "InvalidRequest", PRESIGNED_SIGNED_STREAMING);
        }
        return Outcome.accepted(key.get().caller().asVerified(), chunkSigning(signed, key.get().secret()));
    }

    /** The chunk signing of a header-signed streaming upload, or null for any other request. */
    private static ChunkSigning chunkSigning(Signed signed, String secret) {
        if (signed.presigned() || !ChunkSigning.isSignedStreaming(signed.payloadHash())) {
            return null;
        }
        return new ChunkSigning(SigV4Canonicalizer.signingKey(secret, signed.scopeDate(), signed.region()),
                signed.signature(), AMZ_DATE.format(signed.signedAt()),
                SigV4Canonicalizer.credentialScope(signed.scopeDate(), signed.region()),
                ChunkSigning.STREAMING_PAYLOAD_TRAILER.equals(signed.payloadHash()));
    }

    /** The {@code x-amz-*} headers present but not signed, lowercase and sorted. */
    static List<String> unsignedAmzHeaders(Set<String> headerNames, String signedHeaders) {
        Set<String> signed = new HashSet<>(List.of(signedHeaders.split(";")));
        return headerNames.stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .filter(name -> name.startsWith("x-amz-") && !signed.contains(name))
                .distinct()
                .sorted()
                .toList();
    }

    /** The first authentication parameter the raw query carries more than once, or null. */
    static String repeatedAuthParameter(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        Set<String> seen = new HashSet<>();
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            String name;
            try {
                name = SigV4Canonicalizer.decode(equals >= 0 ? pair.substring(0, equals) : pair);
            } catch (IllegalArgumentException e) {
                // A name with a broken escape is not one of the ASCII authentication parameters.
                LOG.debugv("Undecodable query parameter name {0}: {1}", pair, e.getMessage());
                continue;
            }
            if (QUERY_AUTH_PARAMETERS.contains(name) && !seen.add(name)) {
                return name;
            }
        }
        return null;
    }

    private Outcome freshness(Signed signed) {
        Instant now = clock.instant();
        if (signed.presigned()) {
            if (now.isAfter(signed.signedAt().plusSeconds(signed.expiresSeconds()))) {
                return Outcome.rejected(403, "AccessDenied", "Request has expired");
            }
            if (signed.signedAt().isAfter(now.plus(MAX_CLOCK_SKEW))) {
                return Outcome.rejected(403, "AccessDenied", "Request is not valid yet");
            }
            return null;
        }
        if (Duration.between(signed.signedAt(), now).abs().compareTo(MAX_CLOCK_SKEW) > 0) {
            return Outcome.rejected(403, "RequestTimeTooSkewed",
                    "The difference between the request time and the current time is too large.");
        }
        return null;
    }

    private static boolean signatureMatches(S3Request request, Signed signed, String secret) {
        try {
            String canonicalRequest = SigV4Canonicalizer.canonicalRequest(request.method(), request.rawPath(),
                    SigV4Canonicalizer.canonicalQuery(request.rawQuery(), signed.presigned()),
                    signed.signedHeaders(), request.header(), signed.payloadHash());
            String stringToSign = SigV4Canonicalizer.stringToSign(AMZ_DATE.format(signed.signedAt()),
                    SigV4Canonicalizer.credentialScope(signed.scopeDate(), signed.region()), canonicalRequest);
            String expected = SigV4Canonicalizer.signature(secret, signed.scopeDate(), signed.region(), stringToSign);
            return SigV4Canonicalizer.sameSignature(expected, signed.signature());
        } catch (IllegalArgumentException e) {
            // A query with a broken percent escape cannot be canonicalized, so nothing can match it.
            LOG.debugv("Cannot canonicalize {0} {1}: {2}", request.method(), request.rawPath(), e.getMessage());
            return false;
        }
    }

    private static Parsed parseHeader(S3Request request, String authorization) {
        if (!authorization.startsWith(SigV4Canonicalizer.ALGORITHM + " ")) {
            return malformed(MALFORMED_HEADER, "The authorization header you provided is invalid.");
        }
        Map<String, String> components = components(authorization);
        String credential = components == null ? null : components.get("Credential");
        String signedHeaders = components == null ? null : components.get("SignedHeaders");
        String signature = components == null ? null : components.get("Signature");
        if (credential == null || signedHeaders == null || signature == null) {
            return malformed(MALFORMED_HEADER, "The authorization header is malformed; the authorization header "
                    + "requires three components: Credential, SignedHeaders, and Signature.");
        }
        String[] scope = credential.split("/");
        if (scope.length != 5 || !SigV4Canonicalizer.TERMINATOR.equals(scope[4])) {
            return malformed(MALFORMED_HEADER, "The authorization header is malformed; the Credential is "
                    + "mal-formed; expecting \"<YOUR-AKID>/YYYYMMDD/REGION/SERVICE/aws4_request\".");
        }
        if (!SigV4Canonicalizer.SERVICE.equals(scope[3])) {
            return malformed(MALFORMED_HEADER, "The authorization header is malformed; incorrect service \""
                    + scope[3] + "\". This endpoint belongs to \"" + SigV4Canonicalizer.SERVICE + "\".");
        }
        Instant signedAt = headerTime(request.header());
        if (signedAt == null) {
            return new Parsed(null, Outcome.rejected(403, "AccessDenied",
                    "AWS authentication requires a valid Date or x-amz-date header"));
        }
        if (!AMZ_DATE.format(signedAt).startsWith(scope[1])) {
            return malformed(MALFORMED_HEADER, "The authorization header is malformed; Date in Credential scope "
                    + "does not match YYYYMMDD from ISO-8601 version of date from HTTP.");
        }
        String payloadHash = request.header().apply("x-amz-content-sha256");
        if (payloadHash == null || payloadHash.isBlank()) {
            return new Parsed(null, Outcome.rejected(400, "InvalidRequest",
                    "Missing required header for this request: x-amz-content-sha256"));
        }
        return new Parsed(new Signed(scope[0], scope[1], scope[2], signedHeaders.toLowerCase(Locale.ROOT),
                signature, signedAt, null, payloadHash.trim(), false), null);
    }

    private static Parsed parseQuery(S3Request request) {
        String repeated = repeatedAuthParameter(request.rawQuery());
        if (repeated != null) {
            return malformed(MALFORMED_QUERY, repeated + " must appear only once.");
        }
        UnaryOperator<String> query = request.queryParameter();
        String algorithm = query.apply("X-Amz-Algorithm");
        String credential = query.apply("X-Amz-Credential");
        String amzDate = query.apply("X-Amz-Date");
        String expires = query.apply("X-Amz-Expires");
        String signedHeaders = query.apply("X-Amz-SignedHeaders");
        String signature = query.apply(SigV4Canonicalizer.SIGNATURE_PARAMETER);
        if (isBlank(algorithm) || isBlank(credential) || isBlank(amzDate) || isBlank(expires)
                || isBlank(signedHeaders) || isBlank(signature)) {
            return malformed(MALFORMED_QUERY, MISSING_QUERY_PARAMETERS);
        }
        if (!SigV4Canonicalizer.ALGORITHM.equals(algorithm)) {
            return malformed(MALFORMED_QUERY, "X-Amz-Algorithm only supports \"" + SigV4Canonicalizer.ALGORITHM
                    + "\"");
        }
        String[] scope = credential.split("/");
        if (scope.length != 5 || !SigV4Canonicalizer.TERMINATOR.equals(scope[4])
                || !SigV4Canonicalizer.SERVICE.equals(scope[3])) {
            return malformed(MALFORMED_QUERY, "Error parsing the X-Amz-Credential parameter; the Credential is "
                    + "mal-formed; expecting \"<YOUR-AKID>/YYYYMMDD/REGION/SERVICE/aws4_request\".");
        }
        long expiresSeconds;
        try {
            expiresSeconds = Long.parseLong(expires.trim());
        } catch (NumberFormatException e) {
            return new Parsed(null, Outcome.rejected(403, "AccessDenied", "Invalid X-Amz-Expires value."));
        }
        if (expiresSeconds < 1 || expiresSeconds > MAX_PRESIGNED_EXPIRY_SECONDS) {
            return malformed(MALFORMED_QUERY, "X-Amz-Expires must be between 1 and "
                    + MAX_PRESIGNED_EXPIRY_SECONDS + " seconds.");
        }
        Instant signedAt = amzTime(amzDate);
        if (signedAt == null || !amzDate.trim().startsWith(scope[1])) {
            return malformed(MALFORMED_QUERY,
                    "X-Amz-Date must be in the ISO8601 Long Format \"yyyyMMdd'T'HHmmss'Z'\"");
        }
        String payloadHash = request.header().apply("x-amz-content-sha256");
        if (isBlank(payloadHash)) {
            payloadHash = query.apply("X-Amz-Content-Sha256");
        }
        if (isBlank(payloadHash)) {
            payloadHash = SigV4Canonicalizer.UNSIGNED_PAYLOAD;
        }
        return new Parsed(new Signed(scope[0], scope[1], scope[2], signedHeaders.toLowerCase(Locale.ROOT),
                signature, signedAt, expiresSeconds, payloadHash.trim(), true), null);
    }

    /** {@code x-amz-date} in ISO 8601 basic form, else the HTTP {@code Date}; null when neither parses. */
    private static Instant headerTime(UnaryOperator<String> header) {
        String amzDate = header.apply("x-amz-date");
        if (!isBlank(amzDate)) {
            return amzTime(amzDate);
        }
        String httpDate = header.apply("Date");
        if (isBlank(httpDate)) {
            return null;
        }
        try {
            return Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(httpDate.trim()));
        } catch (DateTimeException e) {
            LOG.debugv("Unparseable Date header {0}: {1}", httpDate, e.getMessage());
            return null;
        }
    }

    private static Instant amzTime(String amzDate) {
        try {
            return Instant.from(AMZ_DATE.parse(amzDate.trim()));
        } catch (DateTimeException e) {
            LOG.debugv("Unparseable x-amz-date {0}: {1}", amzDate, e.getMessage());
            return null;
        }
    }

    /** The {@code Name=value} components after the algorithm, or null when one is malformed or repeated. */
    private static Map<String, String> components(String authorization) {
        String parameters = authorization.substring(SigV4Canonicalizer.ALGORITHM.length()).trim();
        Map<String, String> components = new LinkedHashMap<>();
        for (String part : parameters.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                return null;
            }
            String value = trimmed.substring(eq + 1).trim();
            if (value.isEmpty() || components.putIfAbsent(trimmed.substring(0, eq).trim(), value) != null) {
                return null;
            }
        }
        return components;
    }

    private static Parsed malformed(String code, String message) {
        return new Parsed(null, Outcome.rejected(400, code, message));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
