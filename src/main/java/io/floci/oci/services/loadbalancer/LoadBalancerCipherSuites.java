package io.floci.oci.services.loadbalancer;

import javax.net.ssl.SSLContext;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The cipher suites Oracle predefines, in the order of its
 * <a href="https://docs.oracle.com/en-us/iaas/Content/Balance/Tasks/managingciphersuites_topic-Predefined_Cipher_Suites.htm">
 * documentation</a>, and {@code oci-default-http2-ssl-cipher-suite-v1}, which only oci-go-sdk ssl_cipher_suite.go
 * lists. {@code oci-wider-compatible-ssl-cipher-suite-v1} is cut to its ephemeral AES ciphers: no JVM serves the rest.
 */
final class LoadBalancerCipherSuites {

    /** SslConfigurationDetails.cipherSuiteName: "If this field is not specified, the default is ...". */
    static final String DEFAULT = "oci-default-ssl-cipher-suite-v1";
    static final String WIDER_COMPATIBLE = "oci-wider-compatible-ssl-cipher-suite-v1";

    private static final List<String> TLS_13 = List.of("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384",
            "TLS_CHACHA20_POLY1305_SHA256");
    private static final List<String> DHE_RSA = List.of("DHE-RSA-AES256-GCM-SHA384", "DHE-RSA-AES256-SHA256",
            "DHE-RSA-AES128-GCM-SHA256", "DHE-RSA-AES128-SHA256");
    private static final List<String> ECDHE_AES = List.of("ECDHE-ECDSA-AES128-GCM-SHA256",
            "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES128-SHA256", "ECDHE-RSA-AES128-SHA256",
            "ECDHE-ECDSA-AES256-GCM-SHA384", "ECDHE-RSA-AES256-GCM-SHA384", "ECDHE-ECDSA-AES256-SHA384",
            "ECDHE-RSA-AES256-SHA384");
    private static final List<String> RSA_AES = List.of("AES128-GCM-SHA256", "AES128-SHA256", "AES256-GCM-SHA384",
            "AES256-SHA256");
    private static final List<String> HTTP2_TLS_12 = List.of("ECDHE-RSA-AES256-GCM-SHA384",
            "ECDHE-ECDSA-AES256-GCM-SHA384", "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES128-GCM-SHA256",
            "DHE-RSA-AES256-GCM-SHA384", "DHE-RSA-AES128-GCM-SHA256");

    private static final Map<String, List<String>> PREDEFINED = Map.ofEntries(
            Map.entry("oci-tls-12-ssl-cipher-suite-v3", List.of("ECDHE-ECDSA-CHACHA20-POLY1305",
                    "ECDHE-ECDSA-AES256-GCM-SHA384", "ECDHE-ECDSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-GCM-SHA256",
                    "ECDHE-RSA-CHACHA20-POLY1305", "ECDHE-ECDSA-AES256-CCM", "ECDHE-ECDSA-AES128-CCM",
                    "ECDHE-RSA-AES256-GCM-SHA384")),
            Map.entry("oci-fips-tls-12-ssl-cipher-suite-v3", List.of("ECDHE-ECDSA-AES256-GCM-SHA384",
                    "ECDHE-ECDSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES256-CCM",
                    "ECDHE-ECDSA-AES128-CCM", "ECDHE-RSA-AES256-GCM-SHA384")),
            Map.entry("oci-tls-13-ssl-cipher-suite-v3", List.of("TLS_CHACHA20_POLY1305_SHA256",
                    "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_AES_128_CCM_SHA256")),
            Map.entry("oci-fips-tls-13-ssl-cipher-suite-v3", List.of("TLS_AES_128_GCM_SHA256",
                    "TLS_AES_256_GCM_SHA384", "TLS_AES_128_CCM_SHA256")),
            Map.entry("oci-tls-12-13-ssl-cipher-suite-v3", List.of("TLS_CHACHA20_POLY1305_SHA256",
                    "TLS_AES_128_GCM_SHA256", "ECDHE-ECDSA-CHACHA20-POLY1305", "ECDHE-ECDSA-AES256-GCM-SHA384",
                    "TLS_AES_256_GCM_SHA384", "ECDHE-ECDSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-GCM-SHA256",
                    "ECDHE-RSA-CHACHA20-POLY1305", "ECDHE-ECDSA-AES256-CCM", "ECDHE-ECDSA-AES128-CCM",
                    "ECDHE-RSA-AES256-GCM-SHA384", "TLS_AES_128_CCM_SHA256")),
            Map.entry("oci-fips-tls-12-13-ssl-cipher-suite-v3", List.of("TLS_AES_128_GCM_SHA256",
                    "ECDHE-ECDSA-AES256-GCM-SHA384", "TLS_AES_256_GCM_SHA384", "ECDHE-ECDSA-AES128-GCM-SHA256",
                    "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES256-CCM", "ECDHE-ECDSA-AES128-CCM",
                    "ECDHE-RSA-AES256-GCM-SHA384", "TLS_AES_128_CCM_SHA256")),
            Map.entry("oci-default-http2-ssl-cipher-suite-v1", HTTP2_TLS_12),
            Map.entry("oci-default-http2-tls-13-ssl-cipher-suite-v1", TLS_13),
            Map.entry("oci-default-http2-tls-12-13-ssl-cipher-suite-v1", join(HTTP2_TLS_12, TLS_13)),
            Map.entry("oci-tls-13-recommended-ssl-cipher-suite-v1", TLS_13),
            Map.entry("oci-tls-12-13-wider-ssl-cipher-suite-v1", join(TLS_13, ECDHE_AES, RSA_AES)),
            Map.entry("oci-tls-11-12-13-wider-ssl-cipher-suite-v1", join(TLS_13, ECDHE_AES, RSA_AES,
                    List.of("ECDHE-ECDSA-AES128-SHA", "ECDHE-RSA-AES128-SHA", "ECDHE-RSA-AES256-SHA",
                            "ECDHE-ECDSA-AES256-SHA", "AES128-SHA", "AES256-SHA"))),
            Map.entry(DEFAULT, join(List.of("ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-RSA-AES128-SHA256",
                    "ECDHE-RSA-AES256-GCM-SHA384", "ECDHE-RSA-AES256-SHA384"), DHE_RSA)),
            Map.entry("oci-modern-ssl-cipher-suite-v1", join(ECDHE_AES, RSA_AES, DHE_RSA)),
            Map.entry("oci-compatible-ssl-cipher-suite-v1", join(List.of("ECDHE-ECDSA-AES128-GCM-SHA256",
                    "ECDHE-RSA-AES128-GCM-SHA256", "ECDHE-ECDSA-AES128-SHA256", "ECDHE-RSA-AES128-SHA256",
                    "ECDHE-ECDSA-AES128-SHA", "ECDHE-RSA-AES128-SHA", "ECDHE-ECDSA-AES256-GCM-SHA384",
                    "ECDHE-RSA-AES256-GCM-SHA384", "ECDHE-ECDSA-AES256-SHA384", "ECDHE-RSA-AES256-SHA384",
                    "ECDHE-RSA-AES256-SHA", "ECDHE-ECDSA-AES256-SHA", "AES128-GCM-SHA256", "AES128-SHA256",
                    "AES128-SHA", "AES256-GCM-SHA384", "AES256-SHA256", "AES256-SHA"), DHE_RSA)),
            Map.entry(WIDER_COMPATIBLE, join(ECDHE_AES, DHE_RSA, List.of("ECDHE-ECDSA-AES128-SHA",
                    "ECDHE-ECDSA-AES256-SHA", "ECDHE-RSA-AES128-SHA", "ECDHE-RSA-AES256-SHA", "DHE-RSA-AES256-SHA",
                    "DHE-RSA-AES128-SHA"))));

    private static final Pattern AES = Pattern.compile("(?:(ECDHE|DHE)-(RSA|ECDSA)-)?AES(128|256)-(GCM-)?(SHA\\d*)");
    private static final Pattern CHACHA20 = Pattern.compile("ECDHE-(RSA|ECDSA)-CHACHA20-POLY1305");

    private LoadBalancerCipherSuites() {
    }

    @SafeVarargs
    private static List<String> join(List<String>... lists) {
        List<String> joined = new ArrayList<>();
        for (List<String> list : lists) {
            joined.addAll(list);
        }
        return List.copyOf(joined);
    }

    static Set<String> names() {
        return PREDEFINED.keySet();
    }

    /** The ciphers of a predefined suite this JVM serves, by their JSSE names and in the suite's order. */
    static List<String> served(String name) {
        Set<String> supported = supported();
        return PREDEFINED.get(name).stream().map(LoadBalancerCipherSuites::jsseName).filter(supported::contains)
                .toList();
    }

    /** An OpenSSL cipher name as JSSE has it. A TLS 1.3 cipher has one name, and one JSSE lacks stays as it is. */
    static String jsseName(String cipher) {
        Matcher aes = AES.matcher(cipher);
        if (aes.matches()) {
            String keyExchange = aes.group(1) == null ? "RSA" : aes.group(1) + "_" + aes.group(2);
            return "TLS_" + keyExchange + "_WITH_AES_" + aes.group(3) + (aes.group(4) == null ? "_CBC_" : "_GCM_")
                    + aes.group(5);
        }
        Matcher chacha20 = CHACHA20.matcher(cipher);
        return chacha20.matches() ? "TLS_ECDHE_" + chacha20.group(1) + "_WITH_CHACHA20_POLY1305_SHA256" : cipher;
    }

    private static Set<String> supported() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, null, null);
            return Set.of(context.getSupportedSSLParameters().getCipherSuites());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("This JVM has no TLS", e);
        }
    }
}
