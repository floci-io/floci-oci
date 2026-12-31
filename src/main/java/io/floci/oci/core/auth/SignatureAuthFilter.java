package io.floci.oci.core.auth;

import io.floci.oci.config.EmulatorConfig;
import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.common.OciErrorResponse;
import io.floci.oci.core.common.Regions;
import io.floci.oci.core.common.OpcRequestIdFilter;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.core.common.S3ErrorResponse;
import io.floci.oci.core.tenancy.TenancyRegistry;
import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Populates {@link RequestContext} with the tenancy/user parsed from the OCI Signature
 * {@code Authorization} header, falling back to the configured default tenancy, and with the
 * region named by the {@code Host} header, falling back to the tenancy's home region (which is
 * the configured default region for a tenancy not registered yet). A regional {@code Host} also
 * becomes the base of the URLs returned to the client, so following them stays in that region.
 *
 * <p>When {@code floci-oci.auth.require-signature=true}, requests whose Authorization
 * header is missing or structurally malformed are rejected with 401 NotAuthenticated.
 * When {@code floci-oci.auth.signature-verification} is not {@code off}, an OCI-signed request is
 * verified by {@link RequestAuthenticator} over the URI the client signed (this filter runs before
 * any URI rewrite), and a failure is 401 NotAuthenticated. A signature over {@code x-content-sha256}
 * has its body checked later, by {@link SignedBodyFilter}, on the worker thread.
 *
 * <p>On the Amazon S3 Compatibility API host a request is SigV4-signed instead, and
 * {@link SigV4Authenticator} applies the same mode to it; its failures, and an unsigned request when
 * {@code require-signature} is on or the mode is {@code strict}, are S3 XML errors. That host has no
 * exempt paths, since every path on it is a bucket or an object. The internal {@code /_s3compat} root that
 * host is rewritten onto gets the same treatment when it is called directly, so no route into the S3
 * resource escapes SigV4.
 * An unsigned CORS preflight is exempt on every host, so {@code GlobalCorsFilter} can answer it.
 * Emulator-internal endpoints ({@code /health}, {@code /_floci/…}, the deprecated {@code /_floci-oci/…}) and Object Storage
 * pre-authenticated requests ({@code /p/…}) are always exempt.
 */
@Provider
@PreMatching
@Priority(Priorities.AUTHENTICATION)
public class SignatureAuthFilter implements ContainerRequestFilter {

    private static final Logger LOG = Logger.getLogger(SignatureAuthFilter.class);

    /** The token endpoint the OCIR data plane advertises in its Bearer challenge. */
    public static final String OCIR_TOKEN_PATH = "20180419/docker/token";

    /** The auth service's X.509 federation endpoint, which instance principals exchange certificates at. */
    public static final String INSTANCE_PRINCIPAL_FEDERATION_PATH = "v1/x509";

    /** The internal root a gateway hostname's requests are rewritten onto, without its leading slash. */
    public static final String API_GATEWAY_ROOT = "_apigw/";

    /** The internal root S3 Compatibility API requests are rewritten onto, without its leading slash. */
    static final String S3_COMPAT_ROOT = "_s3compat";

    /**
     * Notifications confirmation and unsubscribe links are opened unsigned, from an email client, a
     * browser or the subscribed endpoint; the handler checks the link's own token instead.
     */
    private static final Pattern ONS_SUBSCRIPTION_LINK =
            Pattern.compile("20181201/subscriptions/[^/]+/(confirmation|unsubscription)");

    /**
     * Injected lazily: this filter is instantiated during Quarkus static init,
     * before runtime config mappings are registered.
     */
    @Inject
    // Qualified: jakarta.ws.rs.ext.Provider is imported for the @Provider annotation.
    jakarta.inject.Provider<EmulatorConfig> configProvider;

    @Inject
    jakarta.inject.Provider<TenancyRegistry> tenancies;

    @Inject
    RequestContext requestContext;

    @Inject
    jakarta.inject.Provider<RequestAuthenticator> authenticator;

    @Inject
    jakarta.inject.Provider<SigV4Authenticator> sigV4;

    @Override
    public void filter(ContainerRequestContext ctx) {
        requestContext.setRequestId(OpcRequestIdFilter.requestIdOf(ctx));
        EmulatorConfig config = configProvider.get();
        // SigV4 credentials count only on the S3 Compatibility API, by its host or its internal root: a
        // native route keeps its OCI signature requirement whatever S3-looking header or query it carries.
        boolean s3Compat = AccessKeyResolver.isS3CompatHost(ctx.getHeaderString(HttpHeaders.HOST))
                || isS3CompatRoot(ctx.getUriInfo().getPath());
        // A browser never signs a preflight, so the CORS filter, which runs after this one, has to answer it.
        boolean preflight = isCorsPreflight(ctx);
        boolean exempt = preflight || (!s3Compat && isExempt(ctx.getUriInfo().getPath()));

        if (s3Compat && !preflight) {
            Optional<SigV4Authenticator.Outcome> mixed = sigV4.get().mixedAuthRejection(s3Request(ctx));
            if (mixed.isPresent()) {
                abortS3(ctx, mixed.get().rejection());
                return;
            }
        }
        String authorization = ctx.getHeaderString(HttpHeaders.AUTHORIZATION);
        Optional<AuthContext> auth = OciSignatureParser.parse(authorization);
        if (auth.isPresent() && !exempt) {
            RequestAuthenticator.Authentication outcome = authenticate(ctx, auth.get(), authorization);
            if (outcome.isRejected()) {
                LOG.debugv("Rejected the signature of {0} {1}: {2}", ctx.getMethod(),
                        ctx.getUriInfo().getPath(), outcome.rejection());
                ctx.abortWith(notVerified(outcome.rejection()));
                return;
            }
            auth = Optional.of(outcome.caller());
            if (outcome.caller().verified()
                    && SignatureVerifier.coversBody(OciSignatureParser.parameters(authorization))) {
                ctx.setProperty(SignedBodyFilter.EXPECTED_BODY_HASH,
                        ctx.getHeaderString(SignatureVerifier.BODY_HASH_HEADER));
            }
        }
        if (auth.isEmpty() && s3Compat && !preflight) {
            SigV4Authenticator.Outcome outcome = sigV4.get().authenticate(s3Request(ctx));
            String resource = ctx.getUriInfo().getRequestUri().getRawPath();
            if (outcome.isRejected()) {
                abortS3(ctx, outcome.rejection());
                return;
            }
            if (outcome.anonymous() && (config.auth().requireSignature()
                    || config.auth().signatureVerification() == SignatureVerificationMode.STRICT)) {
                ctx.abortWith(S3ErrorResponse.of(403, "AccessDenied", "Access Denied", resource));
                return;
            }
            auth = outcome.callerIfAny();
            outcome.chunkSigningIfAny().ifPresent(requestContext::setChunkSigning);
        }

        if (auth.isPresent()) {
            requestContext.setCaller(auth.get());
            requestContext.setTenancyId(auth.get().tenancyId());
            requestContext.setUserId(auth.get().userId());
            // Pins the home region on first sight, so a tenancy that only reads keeps it across
            // a later default-region change.
            tenancies.get().get(auth.get().tenancyId());
        } else {
            // An S3 Compatibility API request that got this far passed SigV4Authenticator: an access
            // key no Customer Secret Key owns reaches the default tenancy unless the mode is strict.
            if (!exempt && !s3Compat && config.auth().requireSignature()) {
                ctx.abortWith(notAuthenticated("The required authorization signature is missing or invalid."));
                return;
            }
            requestContext.setTenancyId(config.defaultTenancyId());
        }
        String host = ctx.getHeaderString(HttpHeaders.HOST);
        Optional<String> hostRegion = Regions.inHost(host);
        // A host that names no region (localhost) reaches the tenancy's home region.
        requestContext.setRegion(hostRegion.orElseGet(
                () -> tenancies.get().homeRegionOrDefault(requestContext.getTenancyId())));
        if (hostRegion.isPresent()) {
            requestContext.setBaseUrl(ctx.getUriInfo().getBaseUri().getScheme() + "://" + host);
        }
    }

    /** Verifies the signature over the raw request target and headers the client sent. */
    private RequestAuthenticator.Authentication authenticate(ContainerRequestContext ctx, AuthContext caller,
                                                             String authorization) {
        URI uri = ctx.getUriInfo().getRequestUri();
        String rawQuery = uri.getRawQuery();
        String requestTarget = uri.getRawPath() + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);
        return authenticator.get().authenticate(caller, authorization, ctx.getMethod(), requestTarget,
                ctx::getHeaderString);
    }

    private static void abortS3(ContainerRequestContext ctx, SigV4Authenticator.Rejection rejection) {
        String resource = ctx.getUriInfo().getRequestUri().getRawPath();
        LOG.debugv("Rejected the SigV4 signature of {0} {1}: {2}", ctx.getMethod(), resource, rejection.code());
        ctx.abortWith(S3ErrorResponse.of(rejection.status(), rejection.code(), rejection.message(),
                rejection.extra(), resource));
    }

    /** The S3 request as the client signed it: the raw path and query, before S3CompatHostFilter rewrites them. */
    private static SigV4Authenticator.S3Request s3Request(ContainerRequestContext ctx) {
        URI uri = ctx.getUriInfo().getRequestUri();
        return new SigV4Authenticator.S3Request(ctx.getMethod(), uri.getRawPath(), uri.getRawQuery(),
                ctx::getHeaderString, name -> ctx.getUriInfo().getQueryParameters().getFirst(name),
                ctx.getHeaders().keySet());
    }

    /**
     * Whether this is an unsigned CORS preflight: {@code OPTIONS} with {@code Origin} and
     * {@code Access-Control-Request-Method} and no {@code Authorization} header. Browsers never send
     * credentials on a preflight, and one for a presigned URL reuses the query signed for the follow-up
     * request, so that query is not verified against {@code OPTIONS}. A preflight that carries an
     * {@code Authorization} header, even an empty one, is verified like any other request.
     */
    public static boolean isCorsPreflight(ContainerRequestContext ctx) {
        return "OPTIONS".equalsIgnoreCase(ctx.getMethod())
                && hasText(ctx.getHeaderString("Origin"))
                && hasText(ctx.getHeaderString("Access-Control-Request-Method"))
                && ctx.getHeaderString(HttpHeaders.AUTHORIZATION) == null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Whether {@code path}, with its leading slash, is on the S3 resource's internal root. */
    static boolean isS3CompatRoot(String path) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        return relative.equals(S3_COMPAT_ROOT) || relative.startsWith(S3_COMPAT_ROOT + "/");
    }

    /**
     * 401 NotAuthenticated for a signature that does not verify: the catalog's description followed by
     * the reason, which never repeats the signature.
     */
    static Response notVerified(String reason) {
        return notAuthenticated("The required authentication information was not provided or was incorrect: "
                + reason + ".");
    }

    /** 401 NotAuthenticated, the catalog's code for missing or incorrect authentication information. */
    static Response notAuthenticated(String message) {
        return Response.status(401)
                .type(MediaType.APPLICATION_JSON)
                .entity(new OciErrorResponse("NotAuthenticated", message))
                .build();
    }

    /**
     * Whether {@code path} needs no signature: the health probe, the emulator's own
     * {@code /_floci} and deprecated {@code /_floci-oci} endpoints (which k3s and Docker health checks call unsigned), and Object
     * Storage pre-authenticated requests, whose token is the credential, and API Gateway's data plane.
     * The request path
     * arrives with its leading slash.
     */
    static boolean isExempt(String path) {
        String relative = path.startsWith("/") ? path.substring(1) : path;
        return relative.equals("health")
                || relative.equals("_floci") || relative.startsWith("_floci/")
                || relative.equals("_floci-oci") || relative.startsWith("_floci-oci/")
                || relative.startsWith("p/")
                // API Gateway's data plane, already rewritten from a gateway hostname: API clients never sign.
                || relative.startsWith(API_GATEWAY_ROOT)
                // Docker clients speak the registry protocol and never sign OCI requests.
                || relative.equals("v2") || relative.startsWith("v2/")
                || relative.equals(OCIR_TOKEN_PATH)
                // The instance metadata service is called from inside an instance, with "Bearer Oracle".
                || relative.startsWith("opc/")
                // Instance principal federation is signed with the instance certificate's key under a
                // keyId that names no API key; the endpoint verifies it against the certificate itself.
                || relative.equals(INSTANCE_PRINCIPAL_FEDERATION_PATH)
                || ONS_SUBSCRIPTION_LINK.matcher(relative).matches();
    }
}
