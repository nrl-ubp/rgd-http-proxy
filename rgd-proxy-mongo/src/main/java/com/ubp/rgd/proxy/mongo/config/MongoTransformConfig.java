package com.ubp.rgd.proxy.mongo.config;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code mongo_transform_config.json} file: the contexts of the {@code transform()} calls of the
 * requests, and the protection of the collections.
 */
public class MongoTransformConfig {

    /** Contexts of the {@code $transform} / {@code transform()} calls; their action defaults to Protect. */
    @JsonProperty("transform-function")
    private FunctionPhaseConfig transformFunction = new FunctionPhaseConfig();

    @JsonProperty("collections")
    private List<CollectionTransformConfig> collections = new ArrayList<>();

    public FunctionPhaseConfig getTransformFunction() {
        return transformFunction;
    }

    public void setTransformFunction(FunctionPhaseConfig transformFunction) {
        this.transformFunction = transformFunction;
    }

    public List<CollectionTransformConfig> getCollections() {
        return collections;
    }

    public void setCollections(List<CollectionTransformConfig> collections) {
        this.collections = collections;
    }

    /** @return the first configuration whose patterns match the namespace, {@code null} when none */
    public CollectionTransformConfig find(String database, String collection) {
        if (collections == null || database == null || collection == null) {
            return null;
        }
        for (CollectionTransformConfig config : collections) {
            if (config != null && config.matches(database, collection)) {
                return config;
            }
        }
        return null;
    }

    /** @return the configuration of a namespace {@code db.collection} */
    public CollectionTransformConfig find(String namespace) {
        String[] parts = Namespaces.split(namespace);
        return parts == null ? null : find(parts[0], parts[1]);
    }
}
