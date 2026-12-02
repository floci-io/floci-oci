package io.floci.oci.services.compute;

import io.floci.oci.core.common.JacksonConfig;
import io.floci.oci.core.common.OciException;
import io.floci.oci.core.common.Resettable;
import io.floci.oci.services.compute.model.StoredInstance;
import jakarta.enterprise.context.ApplicationScoped;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.x500.AttributeTypeAndValue;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Instance principals: the certificates the metadata service hands an instance at
 * {@code identity/cert.pem}, {@code identity/key.pem} and {@code identity/intermediate.pem}
 * (oci-go-sdk/common/auth/instance_principal_key_provider.go), and the security token the auth
 * service's {@code /v1/x509} exchanges them for (federation_client.go {@code x509FederationClient}).
 *
 * <p>floci-oci is its own certificate authority: one RSA key, made at first use and kept for the
 * life of the process, signs every instance's leaf certificate and every token. The leaf's subject
 * carries {@code OU=opc-tenant:<tenancy>}, which is where all three SDKs read the tenancy
 * (oci-go-sdk {@code extractTenancyIDFromCertificate}, oci-java-sdk {@code AuthUtils},
 * oci-python-sdk {@code auth_utils}), and {@code OU=opc-instance:} and {@code OU=opc-compartment:},
 * from which floci-oci knows the caller. The token is a JWT whose {@code tenant} and {@code sub}
 * claims name the tenancy and the instance, as {@code OciSignatureParser} reads every security token,
 * and whose {@code jwk} claim is the session key the SDK sent, which strict signature verification
 * checks requests against. The other claims mirror Oracle's tokens and are inferred.
 */
@ApplicationScoped
public class ComputeInstancePrincipals implements Resettable {

    static final Duration LEAF_VALIDITY = Duration.ofHours(24);
    static final Duration LEAF_RENEWAL = Duration.ofHours(1);
    static final Duration TOKEN_VALIDITY = Duration.ofHours(1);
    static final String OPC_TENANT = "opc-tenant:";
    static final String OPC_INSTANCE = "opc-instance:";
    static final String OPC_COMPARTMENT = "opc-compartment:";
    private static final String SIGNATURE_ALGORITHM = "SHA256withRSA";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** A leaf certificate and its unencrypted PKCS#1 key, both PEM. */
    public record Leaf(String certificatePem, String privateKeyPem, Instant notAfter, String compartmentId) {
    }

    /** The instance a verified leaf certificate names. */
    public record Caller(String tenancyId, String instanceId, String compartmentId, PublicKey publicKey,
                         byte[] encoded) {
    }

    private record Authority(KeyPair keys, X509Certificate certificate, String pem) {
    }

    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Leaf> leaves = new ConcurrentHashMap<>();
    // One key per instance for the life of the process: a renewal changes only the certificate, so a
    // guest that reads cert.pem and key.pem on either side of a renewal still gets a matching pair.
    private final Map<String, KeyPair> keys = new ConcurrentHashMap<>();
    private volatile Authority authority;

    public ComputeInstancePrincipals() {
        this(Clock.systemUTC());
    }

    ComputeInstancePrincipals(Clock clock) {
        this.clock = clock;
    }

    /** {@code identity/intermediate.pem}: floci-oci's authority certificate. */
    public String intermediatePem() {
        return authority().pem();
    }

    /**
     * The instance's current leaf, issued again when it is within {@link #LEAF_RENEWAL} of expiring or
     * the instance moved compartments. A renewed leaf certifies the same key.
     */
    public Leaf leaf(StoredInstance instance) {
        return leaves.compute(instance.getId(), (id, current) -> {
            Instant now = clock.instant();
            if (current != null && current.notAfter().isAfter(now.plus(LEAF_RENEWAL))
                    && current.compartmentId().equals(instance.getCompartmentId())) {
                return current;
            }
            return issue(instance, now);
        });
    }

    /** Forgets every leaf; the authority stays, so tokens already issued keep naming their callers. */
    @Override
    public void clear() {
        leaves.clear();
        keys.clear();
    }

    /**
     * The caller named by {@code certificate} (base64 DER, as the SDKs send it, or PEM), when floci-oci
     * issued it and it is still valid. Anything else is 401 NotAuthenticated.
     */
    public Caller verify(String certificate) {
        X509Certificate parsed = parse(certificate);
        try {
            parsed.verify(authority().keys().getPublic());
            parsed.checkValidity(Date.from(clock.instant()));
        } catch (GeneralSecurityException e) {
            throw OciException.notAuthenticated("The instance certificate was not issued by floci-oci or has expired");
        }
        X500Name subject;
        try {
            subject = new JcaX509CertificateHolder(parsed).getSubject();
        } catch (GeneralSecurityException e) {
            throw OciException.notAuthenticated("The instance certificate is unreadable");
        }
        String tenancy = organizationalUnit(subject, OPC_TENANT).orElse(null);
        String instance = organizationalUnit(subject, OPC_INSTANCE).orElse(null);
        if (tenancy == null || instance == null) {
            throw OciException.notAuthenticated("The certificate does not name an instance");
        }
        try {
            return new Caller(tenancy, instance, organizationalUnit(subject, OPC_COMPARTMENT).orElse(null),
                    parsed.getPublicKey(), parsed.getEncoded());
        } catch (GeneralSecurityException e) {
            throw OciException.notAuthenticated("The instance certificate is unreadable");
        }
    }

    /** The colon-separated hex SHA-1 or SHA-256 fingerprint of a certificate, as the SDKs put it in a keyId. */
    static String fingerprint(byte[] encoded, String algorithm) {
        try {
            String hex = HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(encoded));
            StringBuilder joined = new StringBuilder();
            for (int i = 0; i < hex.length(); i += 2) {
                if (i > 0) {
                    joined.append(':');
                }
                joined.append(hex, i, i + 2);
            }
            return joined.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(algorithm + " is not available", e);
        }
    }

    /**
     * A security token for {@code caller}, bound to {@code sessionPublicKey} (base64 DER
     * SubjectPublicKeyInfo, or PEM), valid for {@link #TOKEN_VALIDITY}.
     */
    public String token(Caller caller, String sessionPublicKey) {
        RSAPublicKey session = sessionKey(sessionPublicKey);
        Instant now = clock.instant();
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kid", "floci-oci-session");
        jwk.put("n", unsigned(session.getModulus()));
        jwk.put("e", unsigned(session.getPublicExponent()));
        jwk.put("kty", "RSA");
        jwk.put("alg", "RS256");
        jwk.put("use", "sig");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", caller.instanceId());
        claims.put("opc-certtype", "instance");
        claims.put("iss", "authService.oracle.com");
        claims.put("ptype", "instance");
        claims.put("ttype", "x509");
        claims.put("aud", "oci");
        claims.put("tenant", caller.tenancyId());
        claims.put("opc-tenant", caller.tenancyId());
        claims.put("opc-instance", caller.instanceId());
        if (caller.compartmentId() != null) {
            claims.put("opc-compartment", caller.compartmentId());
        }
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(TOKEN_VALIDITY).getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        try {
            claims.put("jwk", JSON.writeValueAsString(jwk));
            String header = encode(JSON.writeValueAsBytes(Map.of("alg", "RS256", "typ", "JWT",
                    "kid", "floci-oci-instance-principals")));
            String payload = encode(JSON.writeValueAsBytes(claims));
            Signature signer = Signature.getInstance(SIGNATURE_ALGORITHM);
            signer.initSign(authority().keys().getPrivate());
            signer.update((header + "." + payload).getBytes(StandardCharsets.US_ASCII));
            return header + "." + payload + "." + encode(signer.sign());
        } catch (JacksonException | GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign the security token", e);
        }
    }

    private Leaf issue(StoredInstance instance, Instant now) {
        try {
            KeyPair instanceKeys = keys.computeIfAbsent(instance.getId(), id -> rsaKeysUnchecked());
            X500NameBuilder subject = new X500NameBuilder(BCStyle.INSTANCE)
                    .addRDN(BCStyle.CN, commonName(instance.getId()))
                    .addRDN(BCStyle.OU, "opc-certtype:instance")
                    .addRDN(BCStyle.OU, OPC_COMPARTMENT + instance.getCompartmentId())
                    .addRDN(BCStyle.OU, OPC_INSTANCE + instance.getId())
                    .addRDN(BCStyle.OU, OPC_TENANT + instance.getTenancyId());
            Instant notAfter = now.plus(LEAF_VALIDITY);
            Authority ca = authority();
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(ca.certificate(), serial(),
                    Date.from(now.minus(Duration.ofMinutes(5))), Date.from(notAfter), subject.build(), instanceKeys.getPublic())
                    .addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
                    .addExtension(Extension.keyUsage, true,
                            new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            X509Certificate certificate = sign(builder, ca.keys());
            return new Leaf(pem(certificate), pem(instanceKeys.getPrivate()), notAfter, instance.getCompartmentId());
        } catch (GeneralSecurityException | IOException | OperatorCreationException e) {
            throw new IllegalStateException("Could not issue the instance certificate of " + instance.getId(), e);
        }
    }

    /**
     * The leaf's CN: the unique part of the instance OCID, at most RFC 5280's 64 characters (a full
     * OCID is longer). No SDK reads the CN; they all read the {@code OU=opc-*} values.
     */
    static String commonName(String instanceId) {
        String unique = instanceId.substring(instanceId.lastIndexOf('.') + 1);
        return unique.length() > 64 ? unique.substring(0, 64) : unique;
    }

    private Authority authority() {
        Authority current = authority;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (authority == null) {
                authority = newAuthority();
            }
            return authority;
        }
    }

    private Authority newAuthority() {
        try {
            KeyPair keys = rsaKeys();
            Instant now = clock.instant();
            X500Name name = new X500NameBuilder(BCStyle.INSTANCE)
                    .addRDN(BCStyle.CN, "floci-oci instance principals")
                    .addRDN(BCStyle.O, "floci-oci")
                    .build();
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, serial(),
                    Date.from(now.minus(Duration.ofMinutes(5))), Date.from(now.plus(Duration.ofDays(3650))), name,
                    keys.getPublic())
                    .addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
                    .addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
            X509Certificate certificate = sign(builder, keys);
            return new Authority(keys, certificate, pem(certificate));
        } catch (GeneralSecurityException | IOException | OperatorCreationException e) {
            throw new IllegalStateException("Could not create the instance principals authority", e);
        }
    }

    private KeyPair rsaKeys() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048, random);
        return generator.generateKeyPair();
    }

    private KeyPair rsaKeysUnchecked() {
        try {
            return rsaKeys();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not make an RSA key", e);
        }
    }

    private BigInteger serial() {
        return new BigInteger(64, random);
    }

    private static X509Certificate sign(X509v3CertificateBuilder builder, KeyPair issuer)
            throws OperatorCreationException, GeneralSecurityException {
        ContentSigner signer = new JcaContentSignerBuilder(SIGNATURE_ALGORITHM).build(issuer.getPrivate());
        return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
    }

    private static String pem(Object value) throws IOException {
        StringWriter out = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(out)) {
            writer.writeObject(value);
        }
        return out.toString();
    }

    private static X509Certificate parse(String certificate) {
        if (certificate == null || certificate.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: certificate");
        }
        String base64 = certificate.replace("-----BEGIN CERTIFICATE-----", "")
                .replace("-----END CERTIFICATE-----", "").replaceAll("\\s", "");
        try {
            byte[] der = Base64.getDecoder().decode(base64);
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw OciException.invalidParameter("certificate is not an X.509 certificate");
        }
    }

    private static RSAPublicKey sessionKey(String publicKey) {
        if (publicKey == null || publicKey.isBlank()) {
            throw OciException.missingParameter("Missing required parameter: publicKey");
        }
        String base64 = publicKey.replace("-----BEGIN PUBLIC KEY-----", "")
                .replace("-----END PUBLIC KEY-----", "").replaceAll("\\s", "");
        try {
            PublicKey key = KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(base64)));
            return (RSAPublicKey) key;
        } catch (IllegalArgumentException | GeneralSecurityException | ClassCastException e) {
            throw OciException.invalidParameter("publicKey is not an RSA public key");
        }
    }

    private static Optional<String> organizationalUnit(X500Name subject, String prefix) {
        for (RDN rdn : subject.getRDNs(BCStyle.OU)) {
            for (AttributeTypeAndValue value : rdn.getTypesAndValues()) {
                String text = value.getValue() instanceof ASN1String string ? string.getString()
                        : value.getValue().toString();
                if (text.startsWith(prefix)) {
                    return Optional.of(text.substring(prefix.length()));
                }
            }
        }
        return Optional.empty();
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] trimmed = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, trimmed, 0, trimmed.length);
            bytes = trimmed;
        }
        return encode(bytes);
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
