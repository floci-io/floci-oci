package io.floci.oci.core.common;

import jakarta.enterprise.inject.Instance;

import java.util.Optional;

/**
 * The workloads a request names as a backend by OCID, an instance or a private IP, so a load balancer does not
 * depend on the Compute service. Takes the tenancy and region of the backend's owner, since addresses are also
 * asked for outside of a request.
 */
public interface BackendTargets {

    /** Accepts every target and finds none: what a service uses when Compute is not deployed. */
    BackendTargets NONE = new BackendTargets() {
        @Override
        public void requireTarget(String tenancyId, String region, String targetId) {
        }

        @Override
        public Optional<String> address(String tenancyId, String region, String targetId) {
            return Optional.empty();
        }
    };

    /** Throws 400 RelatedResourceNotAuthorizedOrNotFound unless {@code targetId} exists. Called in a request. */
    void requireTarget(String tenancyId, String region, String targetId);

    /** Where {@code targetId} can be reached right now. Called outside of a request. */
    Optional<String> address(String tenancyId, String region, String targetId);

    /** The resolvable implementation, or {@link #NONE}. */
    static BackendTargets of(Instance<BackendTargets> instance) {
        return instance != null && instance.isResolvable() ? instance.get() : NONE;
    }
}
