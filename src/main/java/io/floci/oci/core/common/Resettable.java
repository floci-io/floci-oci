package io.floci.oci.core.common;

/**
 * Interface for services or components that hold in-memory state
 * and need to be cleared when the emulator state is reset.
 */
public interface Resettable {
    void clear();
}
