package com.ubp.rgd.proxy.mongo.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The contexts of the {@code transform()} calls, and the secrets manager of the calls whose
 * jurisdiction argument is empty.
 */
@RegisterForReflection
public class FunctionPhaseConfig extends PhaseConfig {

    /** A label of the secrets manager mapping file; the default secrets manager when absent. */
    @JsonProperty("secrets-manager")
    private String secretsManager;

    public String getSecretsManager() {
        return secretsManager;
    }

    public void setSecretsManager(String secretsManager) {
        this.secretsManager = secretsManager;
    }
}
