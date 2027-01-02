package io.floci.oci.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Checks the VCN, subnet and network security group OCIDs other services take in a request body
 * (OKE, Functions, PostgreSQL), so they do not depend on the Networking service. An id that does
 * not resolve in the caller's tenancy and region is a 400 RelatedResourceNotAuthorizedOrNotFound,
 * the body-reference error of Oracle's global catalog. Null and empty arguments are not checked:
 * whether a field is required is the caller's rule.
 *
 * <p>It also attaches VNICs for services that place something on a subnet (Container Instances),
 * so Core GetVnic can return them.
 */
public interface NetworkReferences {

    /** Accepts every id: what a service uses when Networking is not deployed. */
    NetworkReferences NONE = new NetworkReferences() {
        @Override
        public void requireVcn(String vcnId) {
        }

        @Override
        public void requireSubnets(Collection<String> subnetIds) {
        }

        @Override
        public void requireNsgs(Collection<String> nsgIds) {
        }

        /** A VNIC is regional: it takes the realm and region of the resource it is attached to. */
        @Override
        public String attachVnic(VnicRequest request) {
            Ocids.Ocid owner = Ocids.parse(request.resourceId())
                    .filter(ocid -> ocid.region() != null)
                    .or(() -> Ocids.parse(request.subnetId()).filter(ocid -> ocid.region() != null))
                    .orElseThrow(() -> new IllegalArgumentException(
                            "A VNIC needs a regional resourceId or subnetId to take its region from"));
            return Ocids.generate("vnic", owner.realm(), owner.region());
        }

        @Override
        public void setVnicPrivateIp(String vnicId, String privateIp) {
        }

        @Override
        public void detachVnic(String vnicId) {
        }
    };

    /**
     * A VNIC to create on a subnet (CreateContainerVnicDetails in oci-go-sdk/containerinstances).
     *
     * @param resourceId the OCID of the resource the VNIC is attached to (the container instance)
     * @param privateIp the requested address, or null for the next free one in the subnet
     * @param allocatePrivateIp false to leave the address unset until {@link #setVnicPrivateIp}
     *                          records the one the workload really got
     * @param primary whether this is the resource's primary VNIC ({@code isPrimary}); a Compute
     *                instance's secondary VNICs (AttachVnic) are not
     */
    record VnicRequest(String resourceId, String compartmentId, String availabilityDomain, String subnetId,
                       String displayName, String hostnameLabel, List<String> nsgIds, Boolean skipSourceDestCheck, String privateIp,
                       boolean allocatePrivateIp, boolean publicIpAssigned, Map<String, String> freeformTags,
                       Map<String, Map<String, Object>> definedTags, boolean primary) {

        /** A primary VNIC. */
        public VnicRequest(String resourceId, String compartmentId, String availabilityDomain, String subnetId,
                           String displayName, String hostnameLabel, List<String> nsgIds, Boolean skipSourceDestCheck,
                           String privateIp, boolean allocatePrivateIp, boolean publicIpAssigned,
                           Map<String, String> freeformTags, Map<String, Map<String, Object>> definedTags) {
            this(resourceId, compartmentId, availabilityDomain, subnetId, displayName, hostnameLabel, nsgIds,
                    skipSourceDestCheck, privateIp, allocatePrivateIp, publicIpAssigned, freeformTags, definedTags, true);
        }
    }

    void requireVcn(String vcnId);

    void requireSubnets(Collection<String> subnetIds);

    void requireNsgs(Collection<String> nsgIds);

    /**
     * Creates a VNIC on {@code request.subnetId()} and returns its OCID. Checks the subnet and the
     * NSGs like {@link #requireSubnets} and {@link #requireNsgs}.
     */
    String attachVnic(VnicRequest request);

    /**
     * Records the address the workload of a VNIC created without one really got, again each time
     * it changes (a restarted pod can come back with another); a requested or allocated address
     * is kept.
     */
    void setVnicPrivateIp(String vnicId, String privateIp);

    /** Deletes a VNIC; one that is already gone is ignored. */
    void detachVnic(String vnicId);

    /** Replaces the network security groups of a VNIC. Checks them like {@link #requireNsgs}. */
    default void setVnicNsgs(String vnicId, List<String> nsgIds) {
        requireNsgs(nsgIds);
    }

    /** The private address of a VNIC, or null when it has none or Networking cannot tell. */
    default String vnicPrivateIp(String vnicId) {
        return null;
    }

    /** The OCID of the primary private IP of a VNIC, or null when Networking cannot tell. */
    default String primaryPrivateIpId(String vnicId) {
        return null;
    }

    /** The domain name the VCN resolver gives a subnet, or null when it has none or Networking cannot tell. */
    default String subnetDomainName(String subnetId) {
        return null;
    }

    /** The VCN of a subnet, or null when Networking cannot tell. */
    default String subnetVcnId(String subnetId) {
        return null;
    }

    default void requireSubnet(String subnetId) {
        if (subnetId != null) {
            requireSubnets(List.of(subnetId));
        }
    }

    /**
     * Like {@link #requireSubnets}, and each subnet must also be in {@code vcnId}: a subnet from
     * another VCN is a 400 InvalidParameter naming {@code field}. An implementation that cannot
     * see VCN membership only checks that the subnets exist.
     */
    default void requireSubnetsInVcn(Collection<String> subnetIds, String vcnId, String field) {
        requireSubnets(subnetIds);
    }

    /**
     * Like {@link #requireNsgs}, and each network security group must also be in {@code vcnId}: one
     * from another VCN is a 400 InvalidParameter naming {@code field}. An implementation that
     * cannot see VCN membership only checks that the groups exist.
     */
    default void requireNsgsInVcn(Collection<String> nsgIds, String vcnId, String field) {
        requireNsgs(nsgIds);
    }

    /** The resolvable implementation, or {@link #NONE}. */
    static NetworkReferences of(Instance<NetworkReferences> instance) {
        return instance != null && instance.isResolvable() ? instance.get() : NONE;
    }

    /**
     * The string ids of the JSON list field {@code field}, or an empty list when it is absent. A
     * value that is not a list of strings is a 400 InvalidParameter, so a malformed reference is
     * never stored unchecked.
     */
    static List<String> ids(Object value, String field) {
        List<String> ids = new ArrayList<>();
        if (value == null) {
            return ids;
        }
        if (!(value instanceof Collection<?> items)) {
            throw OciException.invalidParameter(field + " must be a list of OCIDs");
        }
        for (Object item : items) {
            if (!(item instanceof String id)) {
                throw OciException.invalidParameter(field + " must be a list of OCIDs");
            }
            ids.add(id);
        }
        return ids;
    }
}
