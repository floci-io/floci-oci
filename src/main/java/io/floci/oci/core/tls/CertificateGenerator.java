package io.floci.oci.core.tls;

import jakarta.enterprise.context.ApplicationScoped;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfoBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS8EncryptedPrivateKeyInfoBuilder;
import org.bouncycastle.pkcs.jcajce.JcePKCSPBEOutputEncryptorBuilder;
import org.jboss.logging.Logger;

import java.io.StringReader;
import java.io.StringWriter;
import java.math.BigInteger;
import java.net.InetAddress;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

@ApplicationScoped
public class CertificateGenerator {

    private static final Logger LOG = Logger.getLogger(CertificateGenerator.class);
    private static final String ISSUER_DN = "CN=Amazon,OU=Server CA 1B,O=Amazon,C=US";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    /**
     * Pattern matching IPv4 addresses (e.g. 192.168.1.100) and IPv6 addresses
     * (bracketed like [::1] or raw like ::1, fe80::1).
     */
    private static final Pattern IP_ADDRESS_PATTERN = Pattern.compile(
            "^\\[?([0-9a-fA-F:]+)]?$|^(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})$"
    );

    public record GeneratedCertificate(
        String certificatePem,
        String privateKeyPem,
        String serial,
        Instant notBefore,
        Instant notAfter,
        String subject,
        String issuer,
        String signatureAlgorithm
    ) {}

    /**
     * Generates a certificate for local emulation that mimics an ACM-issued certificate:
     * the subject is {@code CN=<domainName>} but the issuer is a cosmetic Amazon CA DN, matching
     * what real ACM returns. It is signed by its own key, so it is <em>not</em> verifiable as a
     * trust anchor (the issuer DN does not match any certificate a client could hold). Use this
     * for ACM responses; use {@link #generateSelfSignedCertificate} for a cert clients must trust.
     *
     * <p>Note: RSA key generation (especially 4096-bit) can take 100-500ms.
     * In production emulator usage, consider moving this to a worker thread
     * or using virtual threads for concurrent certificate generation.</p>
     */
    public GeneratedCertificate generateCertificate(String domainName, List<String> sans, KeyAlgorithm keyAlgorithm) {
        return buildCertificate(domainName, sans, keyAlgorithm, ISSUER_DN, false);
    }

    /**
     * Generates a genuinely self-signed certificate (issuer == subject, marked as a CA) suitable
     * for use as a <em>trust anchor</em>: a client that adds this certificate to its CA store can
     * verify a TLS connection that presents it. Used for Floci's own HTTPS server certificate so
     * that containers (e.g. Lambdas making CDK {@code cfn-response} callbacks over HTTPS) can trust
     * Floci once the certificate is installed in their CA bundle.
     */
    public GeneratedCertificate generateSelfSignedCertificate(String domainName, List<String> sans, KeyAlgorithm keyAlgorithm) {
        return buildCertificate(domainName, sans, keyAlgorithm, "CN=" + domainName, true);
    }

    /**
     * Issues a server certificate for {@code commonName} and {@code sans}, signed by the CA whose
     * certificate and private key are given in PEM. It carries the subject and authority key
     * identifiers strict verifiers (Python 3.13, OpenSSL with {@code X509_STRICT}) require of a
     * certificate that is not self-signed.
     */
    public GeneratedCertificate issueCertificate(String commonName, List<String> sans, KeyAlgorithm keyAlgorithm,
                                                 String issuerCertificatePem, String issuerKeyPem) {
        try {
            X509Certificate issuerCertificate = parseCertificate(issuerCertificatePem);
            PrivateKey issuerKey = parsePrivateKey(issuerKeyPem);
            KeyPair keyPair = generateKeyPair(keyAlgorithm);

            Instant notBefore = Instant.now().minus(1, ChronoUnit.MINUTES);
            Instant notAfter = notBefore.plus(365, ChronoUnit.DAYS);
            BigInteger serial = new BigInteger(128, SECURE_RANDOM);
            String subjectDn = "CN=" + commonName;
            String signatureAlgorithm = issuerKey.getAlgorithm().startsWith("EC") ? "SHA256withECDSA" : "SHA256WithRSA";

            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(issuerCertificate, serial,
                    Date.from(notBefore), Date.from(notAfter), new X500Name(subjectDn), keyPair.getPublic());
            List<GeneralName> names = new ArrayList<>();
            names.add(toGeneralName(commonName));
            if (sans != null) {
                for (String san : sans) {
                    if (!san.equals(commonName)) {
                        names.add(toGeneralName(san));
                    }
                }
            }
            JcaX509ExtensionUtils extensionUtils = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(names.toArray(new GeneralName[0])));
            builder.addExtension(Extension.keyUsage, true,
                    new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.subjectKeyIdentifier, false,
                    extensionUtils.createSubjectKeyIdentifier(keyPair.getPublic()));
            builder.addExtension(Extension.authorityKeyIdentifier, false,
                    extensionUtils.createAuthorityKeyIdentifier(issuerCertificate.getPublicKey()));

            ContentSigner signer = new JcaContentSignerBuilder(signatureAlgorithm)
                    .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                    .build(issuerKey);
            X509Certificate certificate = new JcaX509CertificateConverter()
                    .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                    .getCertificate(builder.build(signer));
            return new GeneratedCertificate(toPem(certificate), toPem(keyPair.getPrivate()), serial.toString(),
                    notBefore, notAfter, subjectDn, issuerCertificate.getSubjectX500Principal().getName(),
                    signatureAlgorithm);
        } catch (CertificateGenerationException e) {
            throw e;
        } catch (Exception e) {
            LOG.error("Failed to issue certificate", e);
            throw new CertificateGenerationException("Certificate issuance failed: " + e.getMessage(), e);
        }
    }

    private GeneratedCertificate buildCertificate(String domainName, List<String> sans, KeyAlgorithm keyAlgorithm,
                                                  String issuerDn, boolean asCa) {
        try {
            KeyPair keyPair = generateKeyPair(keyAlgorithm);

            Instant now = Instant.now();
            Instant notBefore = now;
            Instant notAfter = now.plus(365, ChronoUnit.DAYS);

            BigInteger serial = new BigInteger(128, SECURE_RANDOM);
            String subjectDn = "CN=" + domainName;

            X500Name issuer = new X500Name(issuerDn);
            X500Name subject = new X500Name(subjectDn);

            String signatureAlgorithm = keyAlgorithm.getAlgorithm().equals("EC")
                ? "SHA512withECDSA"
                : "SHA512WithRSA";

            X509v3CertificateBuilder certBuilder = new JcaX509v3CertificateBuilder(
                issuer,
                serial,
                Date.from(notBefore),
                Date.from(notAfter),
                subject,
                keyPair.getPublic()
            );

            // Add Subject Alternative Names
            List<GeneralName> sanList = new ArrayList<>();
            sanList.add(toGeneralName(domainName));
            if (sans != null) {
                for (String san : sans) {
                    if (!san.equals(domainName)) {
                        sanList.add(toGeneralName(san));
                    }
                }
            }
            GeneralNames generalNames = new GeneralNames(sanList.toArray(new GeneralName[0]));
            certBuilder.addExtension(Extension.subjectAlternativeName, false, generalNames);

            // Add Key Usage — a trust-anchor self-signed cert also needs keyCertSign so it can
            // act as its own issuer; an ACM-style leaf only needs digitalSignature/keyEncipherment.
            int keyUsageBits = KeyUsage.digitalSignature | KeyUsage.keyEncipherment;
            if (asCa) {
                keyUsageBits |= KeyUsage.keyCertSign;
            }
            certBuilder.addExtension(Extension.keyUsage, true, new KeyUsage(keyUsageBits));

            // Add Basic Constraints — a trust anchor must be a CA so clients accept it as one.
            certBuilder.addExtension(Extension.basicConstraints, true, new BasicConstraints(asCa));

            // Subject Key Identifier: OpenSSL in strict mode (Python 3.13's default context
            // among others) rejects a CA without one ("Missing Subject Key Identifier"), and
            // certificates issued by this one carry an Authority Key Identifier that matches it.
            certBuilder.addExtension(Extension.subjectKeyIdentifier, false,
                    new JcaX509ExtensionUtils().createSubjectKeyIdentifier(keyPair.getPublic()));

            // Signed with the subject's own private key. For generateCertificate() the issuer DN is
            // a cosmetic Amazon DN (mimicking ACM); for generateSelfSignedCertificate() issuer ==
            // subject, so the cert is a valid self-signed trust anchor.
            ContentSigner signer = new JcaContentSignerBuilder(signatureAlgorithm)
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .build(keyPair.getPrivate());

            X509CertificateHolder certHolder = certBuilder.build(signer);
            X509Certificate cert = new JcaX509CertificateConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                .getCertificate(certHolder);

            String certPem = toPem(cert);
            String keyPem = toPem(keyPair.getPrivate());

            return new GeneratedCertificate(
                certPem,
                keyPem,
                serial.toString(),
                notBefore,
                notAfter,
                subjectDn,
                issuerDn,
                signatureAlgorithm
            );

        } catch (Exception e) {
            LOG.error("Failed to generate certificate", e);
            throw new CertificateGenerationException("Certificate generation failed: " + e.getMessage(), e);
        }
    }

    private KeyPair generateKeyPair(KeyAlgorithm keyAlgorithm) throws Exception {
        KeyPairGenerator keyGen;
        if ("EC".equals(keyAlgorithm.getAlgorithm())) {
            keyGen = KeyPairGenerator.getInstance("EC", BouncyCastleProvider.PROVIDER_NAME);
            keyGen.initialize(new ECGenParameterSpec(keyAlgorithm.getCurveName()), SECURE_RANDOM);
        } else {
            keyGen = KeyPairGenerator.getInstance("RSA", BouncyCastleProvider.PROVIDER_NAME);
            keyGen.initialize(keyAlgorithm.getKeySize(), SECURE_RANDOM);
        }
        return keyGen.generateKeyPair();
    }

    /**
     * Creates the appropriate {@link GeneralName} for a SAN entry.
     * IP addresses (IPv4 and IPv6) use {@code GeneralName.iPAddress},
     * all other values use {@code GeneralName.dNSName}.
     */
    private static GeneralName toGeneralName(String san) {
        if (isIpAddress(san)) {
            try {
                // Strip brackets from IPv6 if present (e.g. [::1] → ::1)
                String raw = san.startsWith("[") && san.endsWith("]")
                        ? san.substring(1, san.length() - 1)
                        : san;
                byte[] addr = InetAddress.getByName(raw).getAddress();
                return new GeneralName(GeneralName.iPAddress,
                        new DEROctetString(addr));
            } catch (Exception e) {
                // Fallback to DNS name if IP parsing fails
                LOG.debugv("Could not parse '{0}' as IP address, treating as DNS name", san);
                return new GeneralName(GeneralName.dNSName, san);
            }
        }
        return new GeneralName(GeneralName.dNSName, san);
    }

    /**
     * Checks whether a SAN value looks like an IP address (IPv4 or IPv6).
     * Wildcard entries (e.g. *.localhost) are never IP addresses.
     */
    static boolean isIpAddress(String value) {
        if (value == null || value.isBlank() || value.startsWith("*")) {
            return false;
        }
        return IP_ADDRESS_PATTERN.matcher(value).matches();
    }

    private String toPem(Object obj) throws Exception {
        StringWriter sw = new StringWriter();
        try (JcaPEMWriter pemWriter = new JcaPEMWriter(sw)) {
            pemWriter.writeObject(obj);
        }
        return sw.toString();
    }

    /**
     * Encrypts a private key using AES-256-CBC (replacing deprecated Triple-DES).
     *
     * @param privateKeyPem The private key in PEM format
     * @param passphrase The passphrase for encryption
     * @return Encrypted private key in PEM format
     */
    public String encryptPrivateKey(String privateKeyPem, String passphrase) {
        try {
            PrivateKey privateKey = parsePrivateKey(privateKeyPem);

            // Use AES-256-CBC instead of deprecated Triple-DES
            JcePKCSPBEOutputEncryptorBuilder encryptorBuilder = new JcePKCSPBEOutputEncryptorBuilder(
                NISTObjectIdentifiers.id_aes256_CBC
            );
            encryptorBuilder.setProvider(BouncyCastleProvider.PROVIDER_NAME);

            PKCS8EncryptedPrivateKeyInfoBuilder pkcs8Builder = new JcaPKCS8EncryptedPrivateKeyInfoBuilder(privateKey);
            PKCS8EncryptedPrivateKeyInfo encryptedInfo = pkcs8Builder.build(
                encryptorBuilder.build(passphrase.toCharArray())
            );

            StringWriter sw = new StringWriter();
            try (JcaPEMWriter pemWriter = new JcaPEMWriter(sw)) {
                pemWriter.writeObject(encryptedInfo);
            }
            return sw.toString();

        } catch (Exception e) {
            LOG.error("Failed to encrypt private key", e);
            throw new CertificateGenerationException("Private key encryption failed: " + e.getMessage(), e);
        }
    }

    public X509Certificate parseCertificate(String certPem) {
        try (PEMParser parser = new PEMParser(new StringReader(certPem))) {
            Object obj = parser.readObject();
            if (obj instanceof X509CertificateHolder holder) {
                return new JcaX509CertificateConverter()
                    .setProvider(BouncyCastleProvider.PROVIDER_NAME)
                    .getCertificate(holder);
            }
            throw new IllegalArgumentException("Invalid certificate PEM format");
        } catch (Exception e) {
            LOG.error("Failed to parse certificate", e);
            throw new CertificateGenerationException("Certificate parsing failed: " + e.getMessage(), e);
        }
    }

    public PrivateKey parsePrivateKey(String keyPem) {
        try (PEMParser parser = new PEMParser(new StringReader(keyPem))) {
            Object obj = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter()
                .setProvider(BouncyCastleProvider.PROVIDER_NAME);

            if (obj instanceof PEMKeyPair pemKeyPair) {
                return converter.getKeyPair(pemKeyPair).getPrivate();
            } else if (obj instanceof PrivateKeyInfo pkInfo) {
                return converter.getPrivateKey(pkInfo);
            }
            throw new IllegalArgumentException("Invalid private key PEM format");
        } catch (Exception e) {
            LOG.error("Failed to parse private key", e);
            throw new CertificateGenerationException("Private key parsing failed: " + e.getMessage(), e);
        }
    }

    public void validateCertificate(X509Certificate cert) {
        try {
            cert.checkValidity();
        } catch (Exception e) {
            throw new IllegalArgumentException("Certificate validation failed: " + e.getMessage(), e);
        }
    }

    public KeyAlgorithm detectKeyAlgorithm(PublicKey publicKey) {
        String algorithm = publicKey.getAlgorithm();
        if ("RSA".equals(algorithm)) {
            try {
                RSAPublicKey rsaKey = (RSAPublicKey) publicKey;
                int keySize = rsaKey.getModulus().bitLength();
                return switch (keySize) {
                    case 1024 -> KeyAlgorithm.RSA_1024;
                    case 3072 -> KeyAlgorithm.RSA_3072;
                    case 4096 -> KeyAlgorithm.RSA_4096;
                    default -> KeyAlgorithm.RSA_2048;
                };
            } catch (Exception e) {
                return KeyAlgorithm.RSA_2048;
            }
        } else if ("EC".equals(algorithm)) {
            try {
                ECPublicKey ecKey = (ECPublicKey) publicKey;
                int fieldSize = ecKey.getParams().getCurve().getField().getFieldSize();
                return switch (fieldSize) {
                    case 384 -> KeyAlgorithm.EC_secp384r1;
                    case 521 -> KeyAlgorithm.EC_secp521r1;
                    default -> KeyAlgorithm.EC_prime256v1;
                };
            } catch (Exception e) {
                return KeyAlgorithm.EC_prime256v1;
            }
        }
        return KeyAlgorithm.RSA_2048;
    }
}
