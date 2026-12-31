package io.floci.oci.services.loadbalancer;

import io.netty.util.NetUtil;

import java.util.Arrays;
import java.util.Optional;

/** An IPv4 or IPv6 block of client addresses. */
record LoadBalancerCidr(byte[] network, int prefix) {

    private static final byte[] IPV4_LOOPBACK = {127, 0, 0, 1};
    private static final byte[] IPV6_LOOPBACK = NetUtil.createByteArrayFromIpAddressString("::1");

    static Optional<LoadBalancerCidr> parse(String text) {
        int slash = text.indexOf('/');
        if (slash < 0 || !text.substring(slash + 1).matches("\\d{1,3}")) {
            return Optional.empty();
        }
        byte[] network = NetUtil.createByteArrayFromIpAddressString(text.substring(0, slash));
        int prefix = Integer.parseInt(text.substring(slash + 1));
        return network == null || prefix > network.length * 8 ? Optional.empty()
                : Optional.of(new LoadBalancerCidr(network, prefix));
    }

    /**
     * False for an address of the other family, and for null. {@code ::1} is {@code 127.0.0.1} to an IPv4 block: a
     * client that opens {@code localhost} does not choose which of them it gets.
     */
    boolean contains(String address) {
        byte[] candidate = address == null ? null : NetUtil.createByteArrayFromIpAddressString(address);
        if (network.length == IPV4_LOOPBACK.length && Arrays.equals(candidate, IPV6_LOOPBACK)) {
            candidate = IPV4_LOOPBACK;
        }
        if (candidate == null || candidate.length != network.length) {
            return false;
        }
        for (int bit = 0; bit < prefix; bit++) {
            int mask = 0x80 >> (bit % 8);
            if ((candidate[bit / 8] & mask) != (network[bit / 8] & mask)) {
                return false;
            }
        }
        return true;
    }
}
