package io.floci.oci.services.loadbalancer.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A certificate bundle (Certificate in oci-go-sdk/loadbalancer). The private key is kept without its
 * passphrase, for the listeners that present the certificate, and no read returns it.
 */
@RegisterForReflection
public class StoredCertificate {

    private String certificateName;
    private String publicCertificate;
    private String caCertificate;
    /** PKCS#8 in PEM. Not part of the wire shape. */
    private String privateKey;

    public StoredCertificate() {
    }

    public StoredCertificate(StoredCertificate other) {
        this.certificateName = other.certificateName;
        this.publicCertificate = other.publicCertificate;
        this.caCertificate = other.caCertificate;
        this.privateKey = other.privateKey;
    }

    public Map<String, Object> toWire() {
        Map<String, Object> wire = new LinkedHashMap<>();
        wire.put("certificateName", certificateName);
        wire.put("publicCertificate", publicCertificate);
        wire.put("caCertificate", caCertificate);
        return wire;
    }

    public String getCertificateName() {
        return certificateName;
    }

    public void setCertificateName(String certificateName) {
        this.certificateName = certificateName;
    }

    public String getPublicCertificate() {
        return publicCertificate;
    }

    public void setPublicCertificate(String publicCertificate) {
        this.publicCertificate = publicCertificate;
    }

    public String getCaCertificate() {
        return caCertificate;
    }

    public void setCaCertificate(String caCertificate) {
        this.caCertificate = caCertificate;
    }

    public String getPrivateKey() {
        return privateKey;
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey = privateKey;
    }
}
