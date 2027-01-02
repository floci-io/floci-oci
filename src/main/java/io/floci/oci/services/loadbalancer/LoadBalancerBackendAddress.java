package io.floci.oci.services.loadbalancer;

import io.vertx.core.Future;
import io.vertx.core.Vertx;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * Where a backend is reached: its {@code ipAddress}, resolved once when it is a host name (a
 * Docker Compose service name, say). A link-local or wildcard address is refused, so a backend
 * cannot point the load balancer at an instance metadata service such as 169.254.169.254.
 */
public final class LoadBalancerBackendAddress {

    private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9.]+");

    private LoadBalancerBackendAddress() {
    }

    static Future<String> resolve(Vertx vertx, String host) {
        if (isIpLiteral(host)) {
            try {
                return Future.succeededFuture(checked(host));
            } catch (IOException e) {
                return Future.failedFuture(e);
            }
        }
        return vertx.executeBlocking(() -> checked(host), false);
    }

    public static String checked(String host) throws IOException {
        InetAddress[] addresses = InetAddress.getAllByName(host);
        for (InetAddress address : addresses) {
            if (address.isLinkLocalAddress() || address.isAnyLocalAddress()) {
                throw new IOException("Backend address " + host + " resolves to " + address.getHostAddress()
                        + ", which a load balancer does not forward to");
            }
        }
        if (addresses.length == 0) {
            throw new UnknownHostException(host);
        }
        return addresses[0].getHostAddress();
    }

    static boolean isIpLiteral(String host) {
        return host != null && (host.contains(":") || IPV4_LITERAL.matcher(host).matches());
    }
}
