package io.floci.oci.core.tls;

import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.openssl.PEMEncryptedKeyPair;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcePEMDecryptorProviderBuilder;
import org.bouncycastle.pkcs.PKCS8EncryptedPrivateKeyInfo;
import org.bouncycastle.pkcs.PKCSException;
import org.bouncycastle.pkcs.jcajce.JcePKCSPBEInputDecryptorProviderBuilder;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static io.floci.oci.core.common.BouncyCastleInitializer.provider;

/**
 * Reads the certificates and private keys a caller uploads in PEM.
 *
 * <p>Shared code: other Floci emulators read PEM on their own. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public final class PemMaterial {

    private PemMaterial() {
    }

    /** Every certificate in {@code pem}, in its order; at least one. */
    public static List<X509Certificate> certificates(String pem) throws CertificateException {
        List<X509Certificate> certificates = new ArrayList<>();
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            for (Object parsed = parser.readObject(); parsed != null; parsed = parser.readObject()) {
                if (!(parsed instanceof X509CertificateHolder holder)) {
                    throw new CertificateException("it holds something other than certificates");
                }
                certificates.add(new JcaX509CertificateConverter().getCertificate(holder));
            }
        } catch (IOException | RuntimeException e) {
            throw new CertificateException(e.getMessage(), e);
        }
        if (certificates.isEmpty()) {
            throw new CertificateException("no PEM certificate found");
        }
        return certificates;
    }

    /**
     * The RSA or EC private key in {@code pem}, in PKCS#8 or the older OpenSSL form.
     *
     * @param passphrase what decrypts an encrypted key; unused for any other
     */
    public static PrivateKey privateKey(String pem, String passphrase) throws GeneralSecurityException {
        try (PEMParser parser = new PEMParser(new StringReader(pem))) {
            for (Object parsed = parser.readObject(); parsed != null; parsed = parser.readObject()) {
                PrivateKeyInfo info = switch (parsed) {
                    case PrivateKeyInfo key -> key;
                    case PEMKeyPair pair -> pair.getPrivateKeyInfo();
                    case PEMEncryptedKeyPair encrypted -> encrypted.decryptKeyPair(new JcePEMDecryptorProviderBuilder()
                            .setProvider(provider()).build(required(passphrase))).getPrivateKeyInfo();
                    case PKCS8EncryptedPrivateKeyInfo encrypted -> encrypted.decryptPrivateKeyInfo(
                            new JcePKCSPBEInputDecryptorProviderBuilder().setProvider(provider())
                                    .build(required(passphrase)));
                    default -> null;
                };
                if (info != null) {
                    return KeyFactory.getInstance(algorithm(info)).generatePrivate(
                            new PKCS8EncodedKeySpec(info.getEncoded()));
                }
            }
        } catch (IOException | PKCSException | RuntimeException e) {
            throw new InvalidKeyException(e.getMessage(), e);
        }
        throw new InvalidKeyException("no PEM private key found");
    }

    private static char[] required(String passphrase) throws InvalidKeyException {
        if (passphrase == null) {
            throw new InvalidKeyException("it is encrypted, and no passphrase was given");
        }
        return passphrase.toCharArray();
    }

    private static String algorithm(PrivateKeyInfo info) throws InvalidKeyException {
        ASN1ObjectIdentifier algorithm = info.getPrivateKeyAlgorithm().getAlgorithm();
        if (PKCSObjectIdentifiers.rsaEncryption.equals(algorithm)) {
            return "RSA";
        }
        if (X9ObjectIdentifiers.id_ecPublicKey.equals(algorithm)) {
            return "EC";
        }
        throw new InvalidKeyException("it is neither an RSA nor an EC key");
    }

    /** Whether {@code publicKey} verifies what {@code privateKey} signs. */
    public static boolean isPair(PrivateKey privateKey, PublicKey publicKey) throws GeneralSecurityException {
        if (!privateKey.getAlgorithm().equals(publicKey.getAlgorithm())) {
            return false;
        }
        String algorithm = "EC".equals(privateKey.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA";
        byte[] probe = "floci".getBytes(StandardCharsets.US_ASCII);
        Signature signature = Signature.getInstance(algorithm);
        signature.initSign(privateKey);
        signature.update(probe);
        byte[] signed = signature.sign();
        Signature verifier = Signature.getInstance(algorithm);
        verifier.initVerify(publicKey);
        verifier.update(probe);
        return verifier.verify(signed);
    }

    /** {@code key} as an unencrypted PKCS#8 PEM block. */
    public static String toPem(PrivateKey key) {
        return "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }
}
