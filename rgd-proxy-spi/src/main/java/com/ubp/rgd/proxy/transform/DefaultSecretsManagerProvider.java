package com.ubp.rgd.proxy.transform;

import java.util.Set;
import java.util.UUID;

/**
 * Gives the secrets manager to protect with when nothing in the request selects one.
 * <p>
 * Implemented by the application from its {@code proxy.transform.http-secrets-manager-mapping-file}, so
 * that the modules which transform outside of an HTTP request, such as the file transformation, use
 * the same default as the HTTP endpoints.
 */
public interface DefaultSecretsManagerProvider {

    /** @return the default secrets manager, {@code null} to let the engine use its own default */
    UUID defaultSecretsManager();

    /**
     * The secrets manager a label of the mapping file names, such as {@code CH}.
     *
     * @param label the label, case-insensitive; blank for the default secrets manager
     * @return the secrets manager, {@code null} to let the engine use its own default
     * @throws IllegalArgumentException when the mapping file has no such label
     */
    default UUID secretsManager(String label) {
        if (label == null || label.isBlank()) {
            return defaultSecretsManager();
        }
        throw new IllegalArgumentException("Unknown secrets manager label '" + label + "'");
    }

    /** @return the labels the mapping file declares */
    default Set<String> labels() {
        return Set.of();
    }
}
