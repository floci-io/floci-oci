package io.floci.oci.services.compute;

import io.floci.oci.config.EmulatorConfig.SignatureVerificationMode;
import io.floci.oci.core.auth.OciSignatureParser;
import io.floci.oci.core.auth.RequestAuthenticator;
import io.floci.oci.core.auth.SignatureVerifier;
import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.common.MediaTypes;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.RequestContext;
import io.floci.oci.services.compute.model.StoredInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.Map;

/**
 * The auth service's X.509 federation endpoint, {@code POST https://auth.{region}.{domain}/v1/x509}
 * (oci-go-sdk/common/auth/federation_client.go {@code newAuthClient(region, client, "v1/x509")};
 * oci-python-sdk {@code InstancePrincipalsSecurityTokenSigner}), served on floci-oci's port. The body
 * is {@code X509FederationDetails}: {@code certificate}, {@code publicKey}, {@code intermediateCertificates}
 * and the optional {@code purpose} and {@code fingerprintAlgorithm}; the answer is {@code {"token": ...}}.
 *
 * <p>The certificate must be one floci-oci issued to an instance that is not TERMINATED. With
 * {@code signature-verification} on, the request must also be signed with the certificate's key under
 * the keyId the SDKs use, {@code <tenancy>/fed-x509/<SHA-1 fingerprint>} (Python) or
 * {@code <tenancy>/fed-x509-sha256/<SHA-256 fingerprint>} (Go, Java), the signature must cover
 * {@code x-content-sha256}, and the body must match it. The generic signature filter exempts this path, since that keyId names no
 * API key. The status code and the 401 answers are inferred.
 */
@Path("/v1/x509")
@ApplicationScoped
public class ComputeFederationController {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String DEFAULT_PURPOSE = "DEFAULT";

    private final ComputeService service;
    private final ComputeInstancePrincipals principals;
    private final RequestAuthenticator authenticator;
    private final RequestContext requestContext;
    private final SignatureVerifier verifier = new SignatureVerifier(Clock.systemUTC());

    @Inject
    public ComputeFederationController(ComputeService service, ComputeInstancePrincipals principals,
                                       RequestAuthenticator authenticator, RequestContext requestContext) {
        this.service = service;
        this.principals = principals;
        this.authenticator = authenticator;
        this.requestContext = requestContext;
    }

    @POST
    @Consumes(MediaType.WILDCARD)
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    public Response federate(byte[] body, @Context HttpHeaders headers, @Context UriInfo uri) {
        JsonNode details;
        byte[] raw = body != null ? body : new byte[0];
        try {
            details = raw.length == 0 ? JSON.createObjectNode() : JSON.readTree(raw);
        } catch (JacksonException e) {
            throw OciException.invalidParameter("The request body is not JSON");
        }
        ComputeInstancePrincipals.Caller caller = principals.verify(details.path("certificate").asString(null));
        if (authenticator.mode() != SignatureVerificationMode.OFF) {
            verifySignature(caller, raw, headers, uri);
        }
        checkPurpose(details.path("purpose"));
        StoredInstance instance = service.liveInstance(caller.tenancyId(), caller.instanceId())
                .orElseThrow(() -> OciException.notAuthenticated("Instance " + caller.instanceId()
                        + " is not running in floci-oci"));
        requestContext.setTenancyId(instance.getTenancyId());
        requestContext.setRegion(instance.getRegion());
        String token = principals.token(caller, details.path("publicKey").asString(null));
        return Response.ok(Map.of("token", token)).build();
    }

    /**
     * Only the instance principal purpose is emulated: Java sends {@code DEFAULT}, Python and Go send
     * none, and an explicit JSON null reads as none. Any other purpose would need a token floci-oci
     * cannot mint, so it is refused rather than answered with an instance token. The refused value is
     * not echoed, since the message reaches the log.
     */
    private static void checkPurpose(JsonNode purpose) {
        if (purpose.isMissingNode() || purpose.isNull()
                || (purpose.isString() && DEFAULT_PURPOSE.equals(purpose.asString()))) {
            return;
        }
        throw OciException.invalidParameter("The federation purpose is not supported: floci-oci emulates only "
                + "the instance principal purpose " + DEFAULT_PURPOSE);
    }

    private void verifySignature(ComputeInstancePrincipals.Caller caller, byte[] body, HttpHeaders headers,
                                 UriInfo uri) {
        String authorization = headers.getHeaderString(HttpHeaders.AUTHORIZATION);
        Map<String, String> params = OciSignatureParser.parameters(authorization);
        String keyId = params.get("keyid");
        if (keyId == null) {
            throw OciException.notAuthenticated("The federation request is not signed");
        }
        String[] parts = keyId.split("/");
        String algorithm = parts.length == 3 ? switch (parts[1]) {
            case "fed-x509" -> "SHA-1";
            case "fed-x509-sha256" -> "SHA-256";
            default -> null;
        } : null;
        if (algorithm == null || !parts[0].equals(caller.tenancyId())
                || !parts[2].equalsIgnoreCase(ComputeInstancePrincipals.fingerprint(caller.encoded(), algorithm))) {
            throw OciException.notAuthenticated("The keyId does not name the instance certificate");
        }
        String rawQuery = uri.getRequestUri().getRawQuery();
        String target = uri.getRequestUri().getRawPath() + (rawQuery == null || rawQuery.isEmpty() ? "" : "?" + rawQuery);
        SignatureVerifier.Result result = verifier.verify("POST", target, headers::getHeaderString, params,
                caller.publicKey());
        if (!result.verified()) {
            throw OciException.notAuthenticated("The federation request signature does not verify: " + result.failure());
        }
        // The body carries the session key the token is bound to, so the signature must cover it:
        // otherwise a captured request could be replayed with another publicKey.
        if (!SignatureVerifier.coversBody(params)) {
            throw OciException.notAuthenticated("The federation request signature must cover x-content-sha256");
        }
        String expected = headers.getHeaderString(SignatureVerifier.BODY_HASH_HEADER);
        if (!SignatureVerifier.bodyHash(body).equals(expected)) {
            throw OciException.notAuthenticated("The request body does not match its x-content-sha256");
        }
    }
}
