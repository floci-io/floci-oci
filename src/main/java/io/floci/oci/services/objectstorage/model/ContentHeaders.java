package io.floci.oci.services.objectstorage.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The headers Object Storage keeps with an object and returns on every read without acting on them.
 * One the client did not send is null.
 */
@RegisterForReflection
public record ContentHeaders(String cacheControl, String contentDisposition, String contentEncoding,
                             String contentLanguage) {
}
