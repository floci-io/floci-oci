package io.floci.oci.core.common;

/**
 * Implemented by a service whose containers log in to the local OCIR through a
 * {@link ContainerImageResolver.RegistryMirror} with a secret of their own, so the registry can
 * check it without knowing that service.
 */
public interface RegistryMirrorLogin {

    /** Whether {@code secret} is the one given to {@code resourceId}, a resource of {@code tenancyId}. */
    boolean accepts(String tenancyId, String resourceId, String secret);
}
