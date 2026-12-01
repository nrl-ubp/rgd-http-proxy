package com.ubp.rgd.proxy.mongo.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.ubp.rgd.proxy.sqlgateway.config.PhaseConfig;
import com.ubp.rgd.proxy.transform.config.AbstractTransformConfig;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

/**
 * The protection of a set of collections: which values of their documents (JSON paths), and how they
 * are transformed on the way to the server ({@code before}) and back ({@code after}). A phase that is
 * absent or not active is not performed.
 */
@RegisterForReflection(targets = {CollectionTransformConfig.class, FunctionPhaseConfig.class, EntityTransformConfig.class,
        AbstractTransformConfig.class, PhaseConfig.class, MongoTransformConfig.class})
public class CollectionTransformConfig {

    /** Namespace patterns: {@code db.collection}, {@code *.collection}, {@code db.*}. */
    @JsonProperty("collections")
    private List<String> collections = new ArrayList<>();

    @JsonProperty("before")
    private PhaseConfig before;

    @JsonProperty("after")
    private PhaseConfig after;

    /** The label of the secrets manager to protect with, from the secrets manager mapping file; the default when absent. */
    @JsonProperty("secrets-manager")
    private String secretsManager;

    @JsonProperty("entity-transform-configs")
    private List<EntityTransformConfig> entityTransformConfigs = new ArrayList<>();

    public List<String> getCollections() {
        return collections;
    }

    public void setCollections(List<String> collections) {
        this.collections = collections;
    }

    public PhaseConfig getBefore() {
        return before;
    }

    public void setBefore(PhaseConfig before) {
        this.before = before;
    }

    public PhaseConfig getAfter() {
        return after;
    }

    public void setAfter(PhaseConfig after) {
        this.after = after;
    }

    public List<EntityTransformConfig> getEntityTransformConfigs() {
        return entityTransformConfigs;
    }

    public void setEntityTransformConfigs(List<EntityTransformConfig> entityTransformConfigs) {
        this.entityTransformConfigs = entityTransformConfigs;
    }

    public String getSecretsManager() {
        return secretsManager;
    }

    public void setSecretsManager(String secretsManager) {
        this.secretsManager = secretsManager;
    }

    public boolean isBeforeActive() {
        return before != null && before.isActive();
    }

    public boolean isAfterActive() {
        return after != null && after.isActive();
    }

    /** @return whether one of the patterns matches the namespace */
    public boolean matches(String database, String collection) {
        return collections != null && collections.stream().anyMatch(pattern -> Namespaces.matches(pattern, database, collection));
    }
}
