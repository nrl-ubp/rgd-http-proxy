package com.ubp.rgd.proxy.mongo.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.ubp.rgd.proxy.transform.config.EntityTransformConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.util.regex.Pattern;

/** Reads {@code mongo_transform_config.json}. */
public final class MongoTransformConfigLoader {

    private static final Logger LOG = LoggerFactory.getLogger(MongoTransformConfigLoader.class);

    public static final String PROPERTY = "proxy.mongo.transform-config-file";

    private MongoTransformConfigLoader() {
    }

    /**
     * @param failOnError whether an unusable file stops the application: only when the gateway is enabled
     * @return the configuration; an empty one when the file is missing
     * @throws IllegalStateException when the file is unusable and {@code failOnError} is set
     */
    public static MongoTransformConfig load(String file, boolean failOnError) {
        File configFile = new File(file);
        if (!configFile.exists()) {
            LOG.warn("MongoDB gateway transform config file not found: {} ({}). No collection is protected.", file,
                    PROPERTY);
            return new MongoTransformConfig();
        }
        try {
            MongoTransformConfig config = new ObjectMapper()
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .readValue(configFile, MongoTransformConfig.class);
            validate(config);
            int paths = config.getCollections().stream().mapToInt(c -> c.getEntityTransformConfigs().size()).sum();
            LOG.info("Loaded {} MongoDB collection configuration(s), {} json path(s), from {}",
                    config.getCollections().size(), paths, file);
            return config;
        } catch (IOException | IllegalArgumentException e) {
            String message = "The MongoDB gateway transform configuration " + file + " (" + PROPERTY + ") cannot be used: "
                    + e.getMessage();
            if (failOnError) {
                throw new IllegalStateException(message, e);
            }
            LOG.error(message);
            return new MongoTransformConfig();
        }
    }

    /** @throws IllegalArgumentException for an invalid pattern, json path or extract regex */
    static void validate(MongoTransformConfig config) {
        if (config.getCollections() == null) {
            config.setCollections(new java.util.ArrayList<>());
        }
        for (CollectionTransformConfig collection : config.getCollections()) {
            if (collection.getCollections() == null || collection.getCollections().isEmpty()) {
                throw new IllegalArgumentException("an entry declares no \"collections\"");
            }
            for (String pattern : collection.getCollections()) {
                if (Namespaces.split(pattern) == null) {
                    throw new IllegalArgumentException("invalid collection pattern '" + pattern
                            + "', expected db.collection, *.collection or db.*");
                }
            }
            if (collection.getEntityTransformConfigs() == null) {
                collection.setEntityTransformConfigs(new java.util.ArrayList<>());
            }
            for (EntityTransformConfig entity : collection.getEntityTransformConfigs()) {
                try {
                    JsonPath.compile(entity.getJsonPath());
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("invalid json-path '" + entity.getJsonPath() + "': " + e.getMessage());
                }
                if (entity.getExtractRegex() != null && !entity.getExtractRegex().isEmpty()) {
                    Pattern.compile(entity.getExtractRegex());
                }
            }
        }
    }
}
